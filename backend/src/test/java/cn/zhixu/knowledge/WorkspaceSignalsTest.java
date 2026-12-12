package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.DocumentCommentService;
import cn.zhixu.knowledge.notification.WorkspaceSignals;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Transactional
class WorkspaceSignalsTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired WorkspaceSignals signals;
  @Autowired cn.zhixu.knowledge.content.LibraryAccessRequestService access;
  @Autowired cn.zhixu.knowledge.content.LibraryPermissionService permissions;
  @Autowired DocumentCommentService comments;
  @Autowired MockMvc mvc;
  String owner, author, reviewer, outsider;
  long library, document;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "signals_owner_" + suffix;
    author = "signals_author_" + suffix;
    reviewer = "signals_review_" + suffix;
    outsider = "signals_admin_" + suffix;
    for (String login : List.of(owner, author, reviewer, outsider))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          login,
          login,
          login.equals(outsider) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "通知隔离库", "");
    content.member(owner, library, id(author), "EDITOR");
    content.member(owner, library, id(reviewer), "REVIEWER");
    document = upload("待处理私有资料");
  }

  long id(String login) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, login);
  }

  long upload(String name) {
    return content.upload(author, library, name + ".txt", name.getBytes(StandardCharsets.UTF_8));
  }

  String incoming() {
    return signals.get(reviewer).items().getFirst().key();
  }

  @Test
  void overviewUsesCurrentReviewPermissionAndNeverAdminBypass() {
    content.transition(author, document, 0, "submit");
    assertEquals(1, signals.get(reviewer).incoming());
    assertTrue(signals.get(outsider).items().isEmpty());
    assertTrue(
        signals.get(author).items().stream().allMatch(item -> item.kind().equals("PARSE_RESULT")));
    content.revoke(owner, library, id(reviewer));
    assertTrue(signals.get(reviewer).items().isEmpty());
  }

  @Test
  void readIsPerAccountIdempotentAndDoesNotResolveTask() {
    content.transition(author, document, 0, "submit");
    String key = incoming();
    signals.markRead(reviewer, key);
    signals.markRead(reviewer, key);
    assertTrue(signals.get(reviewer).items().getFirst().read());
    assertEquals(1, signals.get(reviewer).incoming());
    assertFalse(signals.get(owner).items().getFirst().read());
    assertEquals(
        404, assertThrows(ApiException.class, () -> signals.markRead(outsider, key)).status);
  }

  @Test
  void newReviewGenerationDoesNotInheritReadState() {
    content.transition(author, document, 0, "submit");
    String first = incoming();
    signals.markRead(reviewer, first);
    content.transition(reviewer, document, 1, "reject", "核对编号");
    assertEquals(1, signals.get(author).returned());
    content.transition(author, document, 2, "submit");
    assertNotEquals(first, incoming());
    assertFalse(signals.get(reviewer).items().getFirst().read());
    assertEquals(0, signals.get(author).returned());
  }

  @Test
  void revokedItemsCannotBeAcknowledgedThroughAnOldKey() {
    content.transition(author, document, 0, "submit");
    String key = incoming();
    content.revoke(owner, library, id(reviewer));
    assertEquals(
        404, assertThrows(ApiException.class, () -> signals.markRead(reviewer, key)).status);
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM workspace_notification_read WHERE user_id=?",
            Long.class,
            id(reviewer)));
  }

  @Test
  void mentionRemainsGenericAfterRevocationAndTargetRechecksAccess() {
    content.transition(author, document, 0, "submit");
    content.transition(owner, document, 1, "approve");
    comments.create(author, document, "请查阅", List.of(reviewer));
    var item = signals.get(reviewer).items().getFirst();
    assertEquals("MENTION", item.kind());
    assertNull(item.documentId());
    assertFalse(item.title().contains("私有资料"));
    content.revoke(owner, library, id(reviewer));
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> comments.openNotice(reviewer, item.mentionId()))
            .status);
    assertNull(signals.get(reviewer).items().getFirst().documentId());
  }

  @Test
  void overviewIsBoundedAndMarksOverflowHonestly() {
    for (int index = 0; index < 22; index++)
      content.transition(author, upload("排队" + index), 0, "submit");
    var result = signals.get(reviewer);
    assertEquals(20, result.incoming());
    assertTrue(result.incomingMore());
    assertEquals(20, result.items().size());
    assertNotNull(result.nextCursor());
    var older = signals.get(reviewer, result.nextCursor());
    assertEquals(2, older.incoming());
    assertNull(older.nextCursor());
    assertTrue(older.items().stream().noneMatch(result.items()::contains));
    var key = older.items().getFirst().key();
    signals.markRead(reviewer, key, result.nextCursor());
    assertTrue(signals.get(reviewer, result.nextCursor()).items().getFirst().read());
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> signals.markRead(outsider, key, result.nextCursor()))
            .status);
    content.revoke(owner, library, id(reviewer));
    assertTrue(signals.get(reviewer, result.nextCursor()).items().isEmpty());
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> signals.markRead(reviewer, key, result.nextCursor()))
            .status);
  }

  @Test
  void invalidCursorCannotBecomeAnUnboundedQuery() {
    for (String cursor : List.of("", "-1.0.0.0.0.0", "9223372036854775808.0.0.0.0.0", "1.2.3")) {
      assertEquals(
          400, assertThrows(ApiException.class, () -> signals.get(reviewer, cursor)).status);
    }
  }

  @Test
  void endpointsRequireSessionAndCsrfAndRejectForeignKeys() throws Exception {
    content.transition(author, document, 0, "submit");
    String key = incoming();
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(get("/api/workspace/signals")).andExpect(status().isUnauthorized());
    mvc.perform(
            post("/api/workspace/notifications/" + key + "/read")
                .with(user(reviewer))
                .session(session))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/workspace/notifications/" + key + "/read")
                .with(user(reviewer))
                .with(csrf())
                .session(session))
        .andExpect(status().isNoContent());
    mvc.perform(
            post("/api/workspace/notifications/" + key + "/read")
                .with(user(outsider))
                .with(csrf())
                .session(session))
        .andExpect(status().isNotFound());
  }

  @Test
  void accessApprovalNoticesFollowCurrentManagementScopeAndDisappearAfterDecision() {
    var entry = access.rotate(owner, library, 0);
    var request = access.submit(author, entry.code(), List.of("READ", "DOWNLOAD"), 1, "需要查看资料");
    permissions.member(owner, library, id(reviewer), List.of("READ", "MANAGE"));
    var notice =
        signals.get(reviewer).items().stream()
            .filter(i -> i.kind().equals("ACCESS_REQUEST"))
            .findFirst()
            .orElseThrow();
    assertEquals(request.id(), notice.accessRequestId());
    assertEquals(library, notice.libraryId());
    assertNull(notice.documentId());
    assertEquals(1, signals.get(reviewer).accessRequests());
    signals.markRead(reviewer, notice.key());
    assertTrue(
        signals.get(reviewer).items().stream()
            .filter(i -> i.key().equals(notice.key()))
            .findFirst()
            .orElseThrow()
            .read());
    permissions.member(owner, library, id(reviewer), List.of("READ"));
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> signals.markRead(reviewer, notice.key())).status);
    access.approve(owner, request.id(), request.version(), List.of("READ"), 1, "限阅读");
    assertEquals(0, signals.get(owner).accessRequests());
    assertTrue(signals.get(owner).items().stream().noneMatch(i -> i.key().equals(notice.key())));
  }

  @Test
  void accessResultNotificationsBelongToApplicantAndExpiryCreatesNewGeneration() {
    var entry = access.rotate(owner, library, 0);
    var request = access.submit(author, entry.code(), List.of("READ"), 1, "临时阅读申请");
    access.approve(owner, request.id(), request.version(), List.of("READ"), 1, "已确认用途");
    var approved =
        signals.get(author).items().stream()
            .filter(i -> i.kind().equals("ACCESS_RESULT"))
            .findFirst()
            .orElseThrow();
    assertEquals(request.id(), approved.accessRequestId());
    assertNull(approved.documentId());
    assertTrue(
        signals.get(reviewer).items().stream().noneMatch(i -> i.key().equals(approved.key())));
    signals.markRead(author, approved.key());
    jdbc.update(
        "UPDATE library_access_request SET expires_at=? WHERE id=?",
        java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(60)),
        request.id());
    var expired =
        signals.get(author).items().stream()
            .filter(i -> i.kind().equals("ACCESS_RESULT"))
            .findFirst()
            .orElseThrow();
    assertNotEquals(approved.key(), expired.key());
    assertFalse(expired.read());
    assertTrue(expired.title().contains("到期"));
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> signals.markRead(author, approved.key())).status);
  }
}
