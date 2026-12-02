package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.conversation.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ConversationFeedbackTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ConversationService conversations;
  @Autowired ConversationFeedbackService feedback;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  String owner, reviewer, outsider;
  long library, document, conversation, turn;

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      String url = c.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Disposable database only");
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "fb_owner_" + suffix;
    reviewer = "fb_reviewer_" + suffix;
    outsider = "fb_admin_" + suffix;
    for (String a : List.of(owner, reviewer, outsider))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          a,
          a,
          a.equals(outsider) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "反馈授权库", "");
    content.member(owner, library, uid(reviewer), "REVIEWER");
    document =
        content.upload(owner, library, "差旅制度.txt", "差旅报销正文".getBytes(StandardCharsets.UTF_8));
    content.transition(owner, document, 0, "submit");
    content.transition(reviewer, document, 1, "approve");
    conversation = conversations.create(owner, library, "反馈会话").id();
    turn =
        conversations
            .send(owner, conversation, 0, UUID.randomUUID().toString(), "差旅")
            .turns()
            .getFirst()
            .id();
  }

  long uid(String a) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, a);
  }

  int failure(Runnable r) {
    return assertThrows(ApiException.class, r::run).status;
  }

  ConversationFeedbackService.Feedback save(long version, String comment) {
    return feedback.save(owner, conversation, turn, 1, version, "NOT_HELPFUL", "OUTDATED", comment);
  }

  long count(String table) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM " + table + " WHERE turn_id=?", Long.class, turn);
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM knowledge_conversation WHERE library_id=?", library);
    for (String table :
        List.of(
            "document_provenance_source",
            "document_provenance_library",
            "note_library_submission",
            "document_metadata_history",
            "governance_todo_acknowledgement",
            "document_metadata",
            "document_search_chunk",
            "document_tag",
            "document_text_chunk",
            "revision_text_chunk",
            "document_revision",
            "document_acl",
            "document_task"))
      jdbc.update(
          "DELETE FROM "
              + table
              + " WHERE document_id IN (SELECT id FROM knowledge_document WHERE library_id=?)",
          library);
    jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", library);
    jdbc.update("DELETE FROM library_member WHERE library_id=?", library);
    jdbc.update("DELETE FROM knowledge_library WHERE id=?", library);
    for (String a : List.of(owner, reviewer, outsider)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", a);
      jdbc.update("DELETE FROM app_user WHERE username=?", a);
    }
  }

  @Test
  void savesOnlyStructuredFeedbackAndHistoryWithoutAnswerCopy() {
    assertEquals("EMPTY", feedback.get(owner, conversation, turn, null).current().state());
    var f = save(0, "金额已过期\n请核对");
    assertEquals(1, f.version());
    assertEquals("ACTIVE", f.state());
    assertNotNull(f.updatedAt());
    var detail = feedback.get(owner, conversation, turn, null);
    assertEquals(1, detail.history().size());
    assertEquals(f.comment(), detail.history().getFirst().comment());
    assertEquals(f.version(), detail.history().getFirst().version());
    assertEquals(1, detail.conversationVersion());
    assertEquals(1, count("conversation_feedback_revision"));
    assertEquals(1, conversations.detail(owner, conversation).conversation().version());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND resource_id LIKE ?",
            Long.class,
            owner,
            "%金额已过期%"));
  }

  @Test
  void ownerOnlyAndWrongTurnOrConversationHiddenEvenFromAdmin() {
    save(0, "私有说明");
    for (String a : List.of(reviewer, outsider)) {
      assertEquals(404, failure(() -> feedback.get(a, conversation, turn, null)));
      assertEquals(
          404, failure(() -> feedback.save(a, conversation, turn, 1, 1, "HELPFUL", "NONE", "")));
      assertEquals(404, failure(() -> feedback.withdraw(a, conversation, turn, 1, 1)));
    }
    long other = conversations.create(owner, library, "另一会话").id();
    assertEquals(404, failure(() -> feedback.get(owner, other, turn, null)));
    assertEquals(404, failure(() -> feedback.get(owner, conversation, Long.MAX_VALUE, null)));
  }

  @Test
  void repeatedRetryIsIdempotentAndStaleDifferentEditsConflict() {
    var a = save(0, "旧金额");
    assertEquals(a, save(0, "旧金额"));
    assertEquals(a, save(1, "旧金额"));
    assertEquals(409, failure(() -> save(0, "另一意见")));
    assertEquals(2, save(1, "新意见").version());
    assertEquals(409, failure(() -> save(0, "旧金额")));
    assertEquals(2, count("conversation_feedback_revision"));
  }

  @Test
  void withdrawResubmitAndOldRetryNeverResurrect() {
    save(0, "旧意见");
    var removed = feedback.withdraw(owner, conversation, turn, 1, 1);
    assertEquals("WITHDRAWN", removed.state());
    assertEquals("", removed.comment());
    assertNull(removed.rating());
    assertEquals(removed, feedback.withdraw(owner, conversation, turn, 1, 1));
    assertEquals(409, failure(() -> save(0, "旧意见")));
    assertEquals(
        3, feedback.save(owner, conversation, turn, 1, 2, "HELPFUL", "NONE", "").version());
    assertEquals(3, feedback.get(owner, conversation, turn, null).history().size());
    assertEquals(409, failure(() -> feedback.withdraw(owner, conversation, turn, 1, 1)));
  }

  @Test
  void validationIncludesUnicodeControlsRatingAndRequiredReason() {
    for (String text : List.of(" ", "x".repeat(2001), "bad\u0000input"))
      assertEquals(400, failure(() -> save(0, text)));
    assertEquals(
        400, failure(() -> feedback.save(owner, conversation, turn, 1, 0, "HELPFUL", "OTHER", "")));
    assertEquals(
        400, failure(() -> feedback.save(owner, conversation, turn, 1, 0, "INVALID", "NONE", "")));
    assertEquals(
        400,
        failure(
            () -> feedback.save(owner, conversation, turn, 1, 0, "NOT_HELPFUL", "NONE", "text")));
    assertEquals(400, failure(() -> feedback.get(owner, conversation, turn, 0L)));
    assertEquals(1, save(0, "😀".repeat(2000)).version());
  }

  @Test
  void archivedConversationReadOnlyAndConversationVersionConflict() {
    save(0, "先前意见");
    conversations.update(owner, conversation, 1, "已归档", "ARCHIVED");
    assertEquals(1, feedback.get(owner, conversation, turn, null).current().version());
    assertEquals(
        409, failure(() -> feedback.save(owner, conversation, turn, 2, 1, "HELPFUL", "NONE", "")));
    assertEquals(409, failure(() -> feedback.withdraw(owner, conversation, turn, 2, 1)));
    conversations.update(owner, conversation, 2, "恢复", "ACTIVE");
    assertEquals(409, failure(() -> save(1, "过时页面")));
    assertEquals(
        2, feedback.save(owner, conversation, turn, 3, 1, "HELPFUL", "NONE", "").version());
  }

  @Test
  void aclRevocationHidesCurrentHistoryAndAllWrites() {
    save(0, "不应泄露的说明");
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    assertEquals(404, failure(() -> feedback.get(owner, conversation, turn, null)));
    assertEquals(404, failure(() -> save(1, "越权修改")));
    assertEquals(404, failure(() -> feedback.withdraw(owner, conversation, turn, 1, 1)));
    jdbc.update("INSERT INTO document_acl(document_id,user_id) VALUES (?,?)", document, uid(owner));
    assertEquals("不应泄露的说明", feedback.get(owner, conversation, turn, null).current().comment());
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    assertEquals(404, failure(() -> feedback.get(owner, conversation, turn, null)));
  }

  @Test
  void elapsedValidityAndScheduledSuccessorInvalidateFeedback() {
    save(0, "有效期意见");
    jdbc.update(
        "UPDATE document_metadata SET expires_at=? WHERE document_id=?",
        java.sql.Timestamp.from(Instant.now().plusSeconds(2)),
        document);
    assertNotNull(feedback.get(owner, conversation, turn, null));
    org.awaitility.Awaitility.await()
        .atMost(java.time.Duration.ofSeconds(5))
        .until(
            () -> {
              try {
                feedback.get(owner, conversation, turn, null);
                return false;
              } catch (ApiException e) {
                return e.status == 404;
              }
            });
    jdbc.update("UPDATE document_metadata SET expires_at=NULL WHERE document_id=?", document);
    long successor =
        content.upload(owner, library, "新制度.txt", "新差旅规定".getBytes(StandardCharsets.UTF_8));
    content.transition(owner, successor, 0, "submit");
    content.transition(reviewer, successor, 1, "approve");
    jdbc.update(
        "UPDATE document_metadata SET replacement_document_id=? WHERE document_id=?",
        successor,
        document);
    assertEquals(404, failure(() -> feedback.get(owner, conversation, turn, null)));
  }

  @Test
  void transitiveSourceRevocationInvalidatesFeedback() {
    save(0, "派生资料意见");
    jdbc.update(
        "INSERT INTO"
            + " document_provenance_source(document_id,source_document_id,source_library_id,source_version,dependency_kind)"
            + " VALUES (?,?,?,?,?)",
        document,
        Long.MAX_VALUE,
        library,
        0,
        "REQUIRED");
    assertEquals(404, failure(() -> feedback.get(owner, conversation, turn, null)));
  }

  @Test
  void libraryLossAndAccountRestrictionsHideFeedbackButOwnerCanEraseConversation() {
    save(0, "私有内容");
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    assertEquals(403, failure(() -> feedback.get(owner, conversation, turn, null)));
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE username=?", owner);
    assertEquals(401, failure(() -> save(1, "新意见")));
    jdbc.update("UPDATE app_user SET enabled=TRUE WHERE username=?", owner);
    jdbc.update("DELETE FROM library_member WHERE library_id=? AND user_id=?", library, uid(owner));
    assertEquals(404, failure(() -> feedback.get(owner, conversation, turn, null)));
    conversations.delete(owner, conversation);
    assertEquals(0, count("conversation_feedback"));
    assertEquals(0, count("conversation_feedback_revision"));
  }

  @Test
  void historyPaginationIsStableAndNoEventIsLost() {
    for (int i = 0; i < 23; i++) save(i, "意见" + i);
    var first = feedback.get(owner, conversation, turn, null);
    assertEquals(20, first.history().size());
    assertEquals(23, first.current().version());
    var second = feedback.get(owner, conversation, turn, first.nextBefore());
    assertEquals(
        List.of(3L, 2L, 1L),
        second.history().stream().map(ConversationFeedbackService.Feedback::version).toList());
    assertNull(second.nextBefore());
  }

  @Test
  void auditFailureRollsBackCurrentAndHistory() {
    save(0, "保留原意见");
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(owner, "CONVERSATION_FEEDBACK_SAVED", "CONVERSATION_TURN", turn);
    assertThrows(IllegalStateException.class, () -> save(1, "不应提交"));
    assertEquals("保留原意见", feedback.get(owner, conversation, turn, null).current().comment());
    assertEquals(1, count("conversation_feedback_revision"));
  }

  @Test
  void concurrentSameRetryAndDifferentRevisionRespectVersion() throws Exception {
    var gate = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var a =
          pool.submit(
              () -> {
                gate.await();
                return save(0, "并发重试");
              });
      var b =
          pool.submit(
              () -> {
                gate.await();
                return save(0, "并发重试");
              });
      gate.countDown();
      assertEquals(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
    }
    assertEquals(1, count("conversation_feedback_revision"));
  }

  @Test
  void endpointsRequireCsrfAndIgnoreForgedOwner() throws Exception {
    String url = "/api/conversations/" + conversation + "/turns/" + turn + "/feedback";
    mvc.perform(
            put(url)
                .with(user(owner))
                .contentType("application/json")
                .content(
                    "{\"conversationVersion\":1,\"version\":0,\"rating\":\"HELPFUL\",\"issue\":\"NONE\",\"comment\":\"\"}"))
        .andExpect(status().isForbidden());
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, outsider));
    mvc.perform(get(url).with(user(outsider)).session(session)).andExpect(status().isNotFound());
  }
}
