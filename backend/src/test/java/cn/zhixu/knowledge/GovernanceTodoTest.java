package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.DocumentMetadataService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.notification.GovernanceTodoService;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(GovernanceTodoTest.TestTime.class)
@Transactional
class GovernanceTodoTest {
  static final Instant NOW = Instant.parse("2026-11-14T08:00:00.123456Z");

  static class MutableClock extends Clock {
    Instant current = NOW;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(current, zone);
    }

    @Override
    public Instant instant() {
      return current;
    }
  }

  @TestConfiguration
  static class TestTime {
    @Bean
    @Primary
    MutableClock governanceClock() {
      return new MutableClock();
    }
  }

  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired DocumentMetadataService metadata;
  @Autowired GovernanceService governance;
  @Autowired GovernanceTodoService todos;
  @Autowired MutableClock clock;
  @Autowired MockMvc mvc;
  long library;
  String owner, editor, reader, outsider;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
      String address = connection.getMetaData().getURL();
      if (!address.startsWith("jdbc:h2:mem:")
          && !address.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException(
            "Governance checks require the dedicated disposable test database");
    }
    clock.current = NOW;
    String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "todo_owner_" + suffix;
    editor = "todo_editor_" + suffix;
    reader = "todo_reader_" + suffix;
    outsider = "todo_outside_" + suffix;
    for (String username : List.of(owner, editor, reader, outsider))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role)"
              + " VALUES (?,'unused',?,'USER')",
          username,
          username);
    library = content.createLibrary(owner, "治理待办" + suffix, "");
    content.member(owner, library, id(editor), "EDITOR");
    content.member(owner, library, id(reader), "READER");
  }

  long id(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  long version(long document) {
    return content.read(owner, document).version();
  }

  long libraryVersion() {
    return jdbc.queryForObject(
        "SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
  }

  long document(String title, Instant expiresAt, boolean publish) {
    long document =
        content.upload(
            editor, library, title + ".txt", (title + "正文").getBytes(StandardCharsets.UTF_8));
    if (publish) {
      content.transition(editor, document, 0, "submit");
      content.transition(owner, document, 1, "approve");
    }
    metadata.saveValidity(owner, document, null, expiresAt, null, version(document));
    return document;
  }

  int failure(Runnable action) {
    return assertThrows(ApiException.class, action::run).status;
  }

  GovernanceTodoService.Result pending(String actor) {
    return todos.list(actor, "pending", 0, 20);
  }

  long ackCount() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM governance_todo_acknowledgement WHERE user_id=?",
        Long.class,
        id(owner));
  }

  @Test
  void reminderBoundaryAndExpiryBoundaryAreInclusiveAtMicrosecondPrecision() {
    long soon = document("七天内", NOW.plus(Duration.ofDays(7)), true);
    document("七天外", NOW.plus(Duration.ofDays(7)).plusNanos(1000), true);
    long expired = document("已到期", NOW, true);
    var result = pending(owner);
    assertEquals(NOW, result.asOf());
    assertEquals(2, result.total());
    assertEquals(
        List.of(expired, soon),
        result.items().stream().map(GovernanceTodoService.Item::documentId).toList());
    assertEquals(
        List.of("EXPIRED", "DUE_SOON"),
        result.items().stream().map(GovernanceTodoService.Item::stage).toList());
  }

  @Test
  void onlyCurrentOwnerCanSeeOrAcknowledgeAndAdminHasNoBypass() {
    long document = document("部门制度", NOW, true);
    jdbc.update("UPDATE app_user SET system_role='ADMIN' WHERE username=?", outsider);
    for (String actor : List.of(editor, reader, outsider)) {
      assertEquals(0, pending(actor).total());
      assertEquals(404, failure(() -> todos.acknowledge(actor, document, NOW, "EXPIRED")));
    }
    assertEquals(1, pending(owner).total());
  }

  @Test
  void acknowledgementIsIdempotentAndDoesNotChangeValidityOrDocumentVersion() {
    long document = document("到期知悉", NOW, true);
    long before = version(document);
    todos.acknowledge(owner, document, NOW, "EXPIRED");
    todos.acknowledge(owner, document, NOW, "EXPIRED");
    assertEquals(1, ackCount());
    assertEquals(0, pending(owner).total());
    var result = todos.list(owner, "acknowledged", 0, 20);
    assertEquals(1, result.total());
    assertTrue(result.items().getFirst().acknowledged());
    assertEquals(NOW, result.items().getFirst().acknowledgedAt());
    assertEquals(before, version(document));
    assertEquals(NOW, metadata.read(owner, document).expiresAt());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event"
                + " WHERE actor=? AND action='GOVERNANCE_TODO_ACKNOWLEDGED'",
            Long.class,
            owner));
  }

  @Test
  void expiryStageCreatesNewReminderAfterDueSoonAcknowledgement() {
    Instant expiry = NOW.plusSeconds(1);
    long document = document("阶段变化", expiry, true);
    todos.acknowledge(owner, document, expiry, "DUE_SOON");
    clock.current = expiry;
    assertEquals(1, pending(owner).total());
    assertEquals("EXPIRED", pending(owner).items().getFirst().stage());
    assertEquals(409, failure(() -> todos.acknowledge(owner, document, expiry, "DUE_SOON")));
    todos.acknowledge(owner, document, expiry, "EXPIRED");
    assertEquals(2, ackCount());
    assertEquals(0, pending(owner).total());
  }

  @Test
  void changedExpiryRejectsStaleConfirmationAndRestoredExactDateReusesOriginalEvent() {
    long document = document("变更日期", NOW, true);
    todos.acknowledge(owner, document, NOW, "EXPIRED");
    Instant changed = NOW.plusSeconds(60);
    metadata.saveValidity(owner, document, null, changed, null, version(document));
    assertEquals(1, pending(owner).total());
    assertEquals(409, failure(() -> todos.acknowledge(owner, document, NOW, "EXPIRED")));
    metadata.saveValidity(owner, document, null, NOW, null, version(document));
    assertEquals(0, pending(owner).total());
    assertEquals(1, todos.list(owner, "acknowledged", 0, 20).total());
  }

  @Test
  void removalAndDistantExpiryRemoveCurrentEventWithoutDeletingAcknowledgementHistory() {
    long document = document("取消期限", NOW, true);
    todos.acknowledge(owner, document, NOW, "EXPIRED");
    metadata.saveValidity(owner, document, null, null, null, version(document));
    assertEquals(0, todos.list(owner, "all", 0, 20).total());
    assertEquals(409, failure(() -> todos.acknowledge(owner, document, NOW, "EXPIRED")));
    metadata.saveValidity(
        owner, document, null, NOW.plus(Duration.ofDays(8)), null, version(document));
    assertEquals(0, todos.list(owner, "all", 0, 20).total());
    assertEquals(1, ackCount());
  }

  @Test
  void restrictedDocumentDisappearsFromAllStatesAndCannotBeAcknowledged() {
    long document = document("受限制度", NOW, true);
    todos.acknowledge(owner, document, NOW, "EXPIRED");
    governance.access(owner, document, true, List.of(id(editor)), version(document));
    assertEquals(0, todos.list(owner, "all", 0, 20).total());
    assertEquals(0, todos.list(owner, "acknowledged", 0, 20).total());
    assertEquals(404, failure(() -> todos.acknowledge(owner, document, NOW, "EXPIRED")));
  }

  @Test
  void ownershipTransferMakesNewPersonalTodoAndImmediatelyRemovesOldOwnerAccess() {
    long document = document("交接制度", NOW, true);
    todos.acknowledge(owner, document, NOW, "EXPIRED");
    governance.transferOwner(owner, library, id(editor), libraryVersion());
    assertEquals(0, todos.list(owner, "all", 0, 20).total());
    assertEquals(404, failure(() -> todos.acknowledge(owner, document, NOW, "EXPIRED")));
    assertEquals(1, pending(editor).total());
    todos.acknowledge(editor, document, NOW, "EXPIRED");
    assertEquals(0, pending(editor).total());
  }

  @Test
  void unpublishedFailedRecycledAndDeletedLibraryContentIsExcluded() {
    document("草稿", NOW, false);
    long failed = document("处理失败", NOW, true);
    jdbc.update("UPDATE knowledge_document SET parse_state='FAILED' WHERE id=?", failed);
    long recycled = document("已回收", NOW, true);
    jdbc.update(
        "UPDATE knowledge_document SET deleted_at=CURRENT_TIMESTAMP(6) WHERE id=?", recycled);
    assertEquals(0, pending(owner).total());
    long published = document("正常文档", NOW, true);
    assertEquals(1, pending(owner).total());
    governance.lifecycle(owner, library, "delete", libraryVersion());
    assertEquals(0, pending(owner).total());
    assertEquals(404, failure(() -> todos.acknowledge(owner, published, NOW, "EXPIRED")));
  }

  @Test
  void archivedLibraryRemainsVisibleAndAcknowledgementIsAllowed() {
    long document = document("归档制度", NOW, true);
    governance.lifecycle(owner, library, "archive", libraryVersion());
    assertEquals(1, pending(owner).total());
    todos.acknowledge(owner, document, NOW, "EXPIRED");
    assertEquals(1, todos.list(owner, "acknowledged", 0, 20).total());
  }

  @Test
  void futureEffectiveAndSupersededDocumentsStillExposeOwnExpiryForGovernance() {
    Instant expiry = NOW.plusSeconds(3600);
    long future = document("尚未生效", expiry, true);
    metadata.saveValidity(owner, future, NOW.plusSeconds(60), expiry, null, version(future));
    long old = document("被替代", expiry, true);
    long next = document("替代资料", null, true);
    metadata.saveValidity(owner, old, null, expiry, next, version(old));
    assertEquals("SUPERSEDED", metadata.read(owner, old).validityState());
    assertEquals(2, pending(owner).total());
  }

  @Test
  void paginationCountsAuthorizedRowsOnlyAndUsesDeterministicIdTieBreak() {
    long first = document("第一页", NOW, true);
    long second = document("第二页", NOW, true);
    long hidden = document("隐藏页", NOW, true);
    governance.access(owner, hidden, true, List.of(id(editor)), version(hidden));
    var page0 = todos.list(owner, "all", 0, 1);
    var page1 = todos.list(owner, "all", 1, 1);
    assertEquals(2, page0.total());
    assertEquals(second, page0.items().getFirst().documentId());
    assertEquals(first, page1.items().getFirst().documentId());
    assertTrue(todos.list(owner, "all", 2, 1).items().isEmpty());
  }

  @Test
  void invalidFiltersAndDisabledOrForcedPasswordAccountsAreRejected() {
    document("账号状态", NOW, true);
    assertEquals(400, failure(() -> todos.list(owner, "unknown", 0, 20)));
    assertEquals(400, failure(() -> todos.list(owner, "all", -1, 20)));
    assertEquals(400, failure(() -> todos.list(owner, "all", 0, 51)));
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    assertEquals(403, failure(() -> pending(owner)));
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE username=?", owner);
    assertEquals(401, failure(() -> pending(owner)));
  }

  MockHttpSession session() {
    var session = new MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, owner));
    return session;
  }

  @Test
  void endpointsEnforceLoginCsrfAndRequestValidation() throws Exception {
    long document = document("接口校验", NOW, true);
    mvc.perform(get("/api/governance-todos")).andExpect(status().isUnauthorized());
    mvc.perform(
            post("/api/governance-todos/" + document + "/acknowledge")
                .with(user(owner))
                .session(session())
                .contentType("application/json")
                .content("{\"expiresAt\":\"" + NOW + "\",\"stage\":\"EXPIRED\"}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/governance-todos/" + document + "/acknowledge")
                .with(user(owner))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content("{\"expiresAt\":null,\"stage\":\"invalid\"}"))
        .andExpect(status().isBadRequest());
    assertEquals(0, ackCount());
  }

  @Test
  void endpointReturnsLiveProjectionAndConfirmsWithNoContent() throws Exception {
    long document = document("接口正常", NOW, true);
    mvc.perform(get("/api/governance-todos").with(user(owner)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(1))
        .andExpect(jsonPath("$.items[0].documentId").value(document))
        .andExpect(jsonPath("$.items[0].stage").value("EXPIRED"));
    mvc.perform(
            post("/api/governance-todos/" + document + "/acknowledge")
                .with(user(owner))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content("{\"expiresAt\":\"" + NOW + "\",\"stage\":\"EXPIRED\"}"))
        .andExpect(status().isNoContent());
    assertEquals(0, pending(owner).total());
  }
}
