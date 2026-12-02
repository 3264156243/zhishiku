package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.conversation.ConversationService;
import java.io.*;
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

@SpringBootTest(
    properties = {
      "spring.config.import=",
      "knowledge.bootstrap.password=",
      "knowledge.answer.query-rewrite-enabled=false"
    })
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ConversationTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired DocumentMetadataService metadata;
  @Autowired ConversationService service;
  @Autowired cn.zhixu.knowledge.conversation.GenerationAttemptService attempts;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  @MockitoSpyBean cn.zhixu.knowledge.conversation.MockAnswerModel answerModel;
  String owner, reader, outsider;
  long library, document;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Disposable database only");
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "chat_owner_" + suffix;
    reader = "chat_reader_" + suffix;
    outsider = "chat_admin_" + suffix;
    for (String name : List.of(owner, reader, outsider))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          name,
          name,
          name.equals(outsider) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "问答授权库", "");
    content.member(owner, library, uid(reader), "REVIEWER");
    document =
        content.upload(owner, library, "差旅制度.txt", "差旅报销机密正文".getBytes(StandardCharsets.UTF_8));
    content.transition(owner, document, 0, "submit");
    content.transition(reader, document, 1, "approve");
  }

  long uid(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  long create() {
    return service.create(owner, library, "差旅咨询").id();
  }

  ConversationService.Detail send(long id, long version, String question) {
    return service.send(owner, id, version, UUID.randomUUID().toString(), question);
  }

  int failure(Runnable r) {
    return assertThrows(ApiException.class, r::run).status;
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM knowledge_conversation WHERE library_id=?", library);
    for (String table :
        List.of(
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
    for (String actor : List.of(owner, reader, outsider)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", actor);
      jdbc.update("DELETE FROM app_user WHERE username=?", actor);
    }
  }

  @Test
  void runningGenerationBlocksGovernanceAndExportBeforeOutputBegins() throws Exception {
    long id = create();
    long other = create();
    attempts.begin(owner, id, 0, UUID.randomUUID().toString(), "差旅", null);
    for (String state : List.of("PREPARING", "GENERATING", "CANCEL_REQUESTED")) {
      jdbc.update("UPDATE conversation_generation SET state=? WHERE conversation_id=?", state, id);
      assertEquals(409, failure(() -> service.update(owner, id, 0, "不得改名", "ARCHIVED")));
      assertEquals(409, failure(() -> service.delete(owner, id)));
      assertEquals(409, failure(() -> service.delete(owner, null)));
      var started = new java.util.concurrent.atomic.AtomicBoolean();
      var rejected =
          assertThrows(
              ApiException.class,
              () ->
                  service.export(
                      owner,
                      id,
                      0,
                      (name, size) -> {
                        started.set(true);
                        return new ByteArrayOutputStream();
                      }));
      assertEquals(409, rejected.status);
      assertFalse(started.get());
      assertEquals(0, service.detail(owner, id).conversation().version());
      assertEquals("ACTIVE", service.detail(owner, id).conversation().state());
      assertEquals(0, service.detail(owner, other).conversation().version());
    }
    assertEquals(1, service.update(owner, other, 0, "独立会话仍可整理", "ARCHIVED").version());
  }

  @Test
  void terminalAndExpiredAttemptsDoNotPermanentlyBlockConversationManagement() throws Exception {
    long id = create();
    attempts.begin(owner, id, 0, UUID.randomUUID().toString(), "差旅", null);
    jdbc.update(
        "UPDATE conversation_generation SET deadline_at=? WHERE conversation_id=?",
        java.sql.Timestamp.from(Instant.now().minusSeconds(1)),
        id);
    var updated = service.update(owner, id, 0, "已结束的会话", "ARCHIVED");
    var output = new ByteArrayOutputStream();
    service.export(owner, id, updated.version(), (name, size) -> output);
    assertTrue(output.toString(StandardCharsets.UTF_8).contains("已结束的会话"));
    service.delete(owner, id);
    assertEquals(404, failure(() -> service.detail(owner, id)));
    long ended = create();
    attempts.begin(owner, ended, 0, UUID.randomUUID().toString(), "差旅", null);
    jdbc.update("UPDATE conversation_generation SET state='FAILED' WHERE conversation_id=?", ended);
    assertEquals(1, service.update(owner, ended, 0, "可重新整理", "ACTIVE").version());
    service.delete(owner, ended);
  }

  @Test
  void deleteWaitsForGenerationAdmissionAndThenRejectsWithoutErasingTheConversation()
      throws Exception {
    long id = create();
    var admitted = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var deleting = new CountDownLatch(1);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              if ("GENERATION_STARTED".equals(invocation.getArgument(1))) {
                admitted.countDown();
                if (!release.await(5, TimeUnit.SECONDS))
                  throw new IllegalStateException("Admission fixture timed out");
              }
              return invocation.callRealMethod();
            })
        .when(audit)
        .record(
            org.mockito.ArgumentMatchers.eq(owner),
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.any());
    try (var pool = Executors.newFixedThreadPool(2)) {
      var begin =
          pool.submit(() -> attempts.begin(owner, id, 0, UUID.randomUUID().toString(), "差旅", null));
      assertTrue(admitted.await(5, TimeUnit.SECONDS));
      var removal =
          pool.submit(
              () -> {
                deleting.countDown();
                return failure(() -> service.delete(owner, id));
              });
      assertTrue(deleting.await(2, TimeUnit.SECONDS));
      try {
        assertThrows(TimeoutException.class, () -> removal.get(150, TimeUnit.MILLISECONDS));
      } finally {
        release.countDown();
      }
      assertNotNull(begin.get(5, TimeUnit.SECONDS));
      assertEquals(409, removal.get(5, TimeUnit.SECONDS));
      assertEquals(id, service.detail(owner, id).conversation().id());
    } finally {
      release.countDown();
    }
  }

  @Test
  void followUpProvidesQuestionsButNeverCopiesPriorAnswerIntoModelContext() {
    long id = create();
    var first = send(id, 0, "差旅");
    org.mockito.Mockito.clearInvocations(answerModel);
    var second = send(id, 1, "差旅");
    var request =
        org.mockito.ArgumentCaptor.forClass(
            cn.zhixu.knowledge.conversation.AnswerModel.Request.class);
    org.mockito.Mockito.verify(answerModel).answer(request.capture());
    assertTrue(request.getValue().businessPrompt().contains("对话前问"));
    assertFalse(request.getValue().businessPrompt().contains(first.turns().getFirst().answer()));
    assertEquals("差旅", request.getValue().question());
    assertEquals(1, second.turns().getLast().context().retainedTurns());
    assertEquals(0, second.turns().getLast().context().omittedTurns());
    assertEquals(1, second.turns().getLast().evidence().size());
  }

  @Test
  void historyWindowIsBoundedAndReportsOmissionsWithoutInventingEvidence() {
    long id = create();
    ConversationService.Detail result = null;
    for (int index = 0; index < 10; index++) result = send(id, index, "差旅");
    var turn = result.turns().getLast();
    assertEquals(6, turn.context().retainedTurns());
    assertEquals(3, turn.context().omittedTurns());
    assertEquals(1, turn.evidence().size());
    assertEquals(0, send(create(), 0, "差旅").turns().getFirst().context().retainedTurns());
  }

  long publishOtherTopic() {
    long other =
        content.upload(owner, library, "住宿标准.txt", "住宿报销标准".getBytes(StandardCharsets.UTF_8));
    content.transition(owner, other, 0, "submit");
    content.transition(reader, other, 1, "approve");
    return other;
  }

  @Test
  void historyDependenciesRemainSeparateFromCitationsAndInvalidateTransitiveAnswers()
      throws Exception {
    long other = publishOtherTopic();
    long id = create();
    send(id, 0, "差旅");
    var second = send(id, 1, "住宿");
    assertEquals(other, second.turns().getLast().evidence().getFirst().documentId());
    assertEquals(1, second.turns().getLast().evidence().size());
    send(id, 2, "住宿");
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    var hidden = service.detail(owner, id);
    assertFalse(hidden.turns().getLast().context().available());
    assertTrue(hidden.turns().getLast().answer().contains("隐藏"));
    assertTrue(hidden.turns().getLast().evidence().getFirst().unavailable());
    var output = new ByteArrayOutputStream();
    service.export(owner, id, 3, (name, size) -> output);
    assertFalse(output.toString(StandardCharsets.UTF_8).contains("模拟响应"));
  }

  @Test
  void commitRejectsHistoricalSourceChangeEvenWhenCurrentCitationIsUnchanged() {
    publishOtherTopic();
    long id = create();
    send(id, 0, "差旅");
    var captured =
        service.captureWebRetrieval(owner, id, 1, UUID.randomUUID().toString(), "住宿", null);
    var prepared =
        service.finishWebRetrieval(
            owner,
            captured,
            new cn.zhixu.knowledge.search.HybridAnswerRetrieval.QueryVector(
                captured.query(), null));
    var result = service.generateWeb(owner, prepared);
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    assertEquals(409, failure(() -> service.commitWeb(owner, prepared, result, () -> {})));
    assertEquals(1, service.detail(owner, id).turns().size());
  }

  @Test
  void retryOfEarlierQuestionDoesNotConsumeFutureQuestions() {
    long id = create();
    var first = send(id, 0, "差旅");
    send(id, 1, "差旅");
    var retry =
        service.retry(owner, id, first.turns().getFirst().id(), 2, UUID.randomUUID().toString());
    assertEquals(0, retry.turns().getLast().context().retainedTurns());
    assertEquals(0, retry.turns().getLast().context().omittedTurns());
  }

  @Test
  void priorQuestionWithOutOfScopeAncestorIsExcludedBeforeQueryVector() {
    long ancestor = content.createLibrary(owner, "前问祖先来源", "");
    try {
      jdbc.update(
          "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
          document,
          ancestor);
      long id = create();
      send(id, 0, "差旅");
      var captured =
          service.captureWebRetrieval(owner, id, 1, UUID.randomUUID().toString(), "那北京呢", null);
      assertTrue(captured.history().questions().isEmpty());
      assertEquals(1, captured.history().omittedTurns());
      assertEquals("那北京呢", captured.query().question());
    } finally {
      jdbc.update("DELETE FROM document_provenance_library WHERE document_id=?", document);
      jdbc.update("DELETE FROM library_member WHERE library_id=?", ancestor);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", ancestor);
    }
  }

  @Test
  void legacyTurnsHaveUnknownContextAndCanProvideAuthorizedQuestionContext() {
    long id = create();
    var first = send(id, 0, "差旅");
    jdbc.update(
        "UPDATE conversation_turn SET context_json=NULL WHERE id=?", first.turns().getFirst().id());
    var second = send(id, 1, "差旅");
    assertEquals("NOT_RECORDED", second.turns().getFirst().context().policy());
    assertEquals(1, second.turns().getLast().context().retainedTurns());
  }

  @Test
  void personalOwnershipAndAdminCannotBypass() {
    long id = create();
    assertEquals(1, service.list(owner).size());
    assertTrue(service.list(reader).isEmpty());
    assertTrue(service.list(outsider).isEmpty());
    for (String actor : List.of(reader, outsider)) {
      assertEquals(404, failure(() -> service.detail(actor, id)));
      assertEquals(404, failure(() -> service.update(actor, id, 0, "窃取", "ARCHIVED")));
      assertEquals(
          404, failure(() -> service.send(actor, id, 0, UUID.randomUUID().toString(), "差旅")));
      assertEquals(404, failure(() -> service.delete(actor, id)));
    }
    assertEquals(404, failure(() -> service.create(outsider, library, "无权范围")));
  }

  @Test
  void publishedAuthorizedEvidenceAndMockPolicyAreStored() {
    long id = create();
    var detail = send(id, 0, "差旅");
    assertEquals(1, detail.conversation().version());
    assertEquals(1, detail.turns().size());
    var turn = detail.turns().getFirst();
    assertEquals("mock-v1", turn.engine());
    assertEquals("authorized-keyword-v1", turn.strategy());
    assertTrue(turn.answer().contains("模拟响应"));
    assertFalse(turn.answer().contains("机密正文"));
    assertEquals(document, turn.evidence().getFirst().documentId());
    assertEquals(2, turn.evidence().getFirst().version());
    assertFalse(turn.evidence().getFirst().unavailable());
    assertEquals(detail.turns(), service.detail(owner, id).turns());
  }

  @Test
  void draftAndRestrictedEvidenceNeverEnterConversation() {
    content.upload(owner, library, "草稿专属词.txt", "草稿专属词".getBytes(StandardCharsets.UTF_8));
    assertTrue(send(create(), 0, "草稿专属词").turns().getFirst().evidence().isEmpty());
    jdbc.update(
        "UPDATE knowledge_document SET restricted=TRUE,version=version+1 WHERE id=?", document);
    assertTrue(send(create(), 0, "差旅").turns().getFirst().evidence().isEmpty());
  }

  @Test
  void sourceVersionChangeRedactsHistoryAndExport() throws Exception {
    long id = create();
    send(id, 0, "差旅");
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    var e = service.detail(owner, id).turns().getFirst().evidence().getFirst();
    assertTrue(e.unavailable());
    assertNull(e.documentId());
    assertNull(e.version());
    assertNull(e.title());
    assertNull(e.snippet());
    var out = new ByteArrayOutputStream();
    service.export(owner, id, 1, (name, size) -> out);
    String md = out.toString(StandardCharsets.UTF_8);
    assertTrue(md.contains("摘录已隐藏"));
    assertFalse(md.contains("差旅制度"));
    assertFalse(md.contains("机密正文"));
  }

  @Test
  void sourceAclRevocationHidesEvenFromLibraryOwner() {
    long id = create();
    send(id, 0, "差旅");
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    assertTrue(service.detail(owner, id).turns().getFirst().evidence().getFirst().unavailable());
  }

  @Test
  void expirationIsRecheckedWithoutChangingStoredSourceVersion() {
    long id = create();
    send(id, 0, "差旅");
    jdbc.update(
        "UPDATE document_metadata SET expires_at=? WHERE document_id=?",
        java.sql.Timestamp.from(Instant.parse("2000-01-01T00:00:00Z")),
        document);
    assertTrue(service.detail(owner, id).turns().getFirst().evidence().getFirst().unavailable());
  }

  @Test
  void activeReplacementRedactsPriorEvidence() {
    long id = create();
    send(id, 0, "差旅");
    long next = content.upload(owner, library, "新版制度.txt", "新版本".getBytes(StandardCharsets.UTF_8));
    content.transition(owner, next, 0, "submit");
    content.transition(reader, next, 1, "approve");
    jdbc.update(
        "UPDATE document_metadata SET replacement_document_id=? WHERE document_id=?",
        next,
        document);
    assertTrue(service.detail(owner, id).turns().getFirst().evidence().getFirst().unavailable());
  }

  @Test
  void lostMembershipHidesSessionButOwnerCanEraseIt() {
    long id = service.create(reader, library, "读者会话").id();
    jdbc.update(
        "DELETE FROM library_member WHERE library_id=? AND user_id=?", library, uid(reader));
    assertTrue(service.list(reader).isEmpty());
    assertEquals(404, failure(() -> service.detail(reader, id)));
    service.delete(reader, id);
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_conversation WHERE id=?", Long.class, id));
  }

  @Test
  void requestRetryIsIdempotentAndMismatchedPayloadConflicts() {
    long id = create();
    String key = UUID.randomUUID().toString();
    service.send(owner, id, 0, key, "差旅");
    service.send(owner, id, 0, key.toUpperCase(Locale.ROOT), "差旅");
    assertEquals(1, service.detail(owner, id).turns().size());
    assertEquals(409, failure(() -> service.send(owner, id, 1, key, "不同问题")));
    assertEquals(409, failure(() -> send(id, 0, "新问题")));
  }

  @Test
  void archivedConversationIsReadOnlyAndCanBeRestored() {
    long id = create();
    service.update(owner, id, 0, "修改会话", "ARCHIVED");
    assertEquals(409, failure(() -> send(id, 1, "差旅")));
    assertTrue(service.detail(owner, id).turns().isEmpty());
    service.update(owner, id, 1, "修改会话", "ACTIVE");
    send(id, 2, "差旅");
    assertEquals(3, service.detail(owner, id).conversation().version());
    assertEquals(409, failure(() -> service.update(owner, id, 2, "覆盖标题", "ACTIVE")));
  }

  @Test
  void invalidRequestsAndQuotasAreBounded() {
    assertEquals(400, failure(() -> service.create(owner, library, "\n")));
    long id = create();
    assertEquals(400, failure(() -> send(id, 0, "a".repeat(257))));
    assertEquals(400, failure(() -> service.send(owner, id, 0, "invalid", "差旅")));
    assertEquals(400, failure(() -> service.update(owner, id, 0, "标题", "INVALID")));
    for (int i = 0; i < 99; i++) service.create(owner, library, "会话" + i);
    assertEquals(409, failure(() -> service.create(owner, library, "超限")));
    service.delete(owner, null);
    assertTrue(service.list(owner).isEmpty());
  }

  @Test
  void fiftyTurnLimitPreventsUnboundedContext() {
    long id = create();
    for (int i = 0; i < 50; i++) send(id, i, "空结果" + i);
    assertEquals(409, failure(() -> send(id, 50, "超限")));
    assertEquals(50, service.detail(owner, id).turns().size());
  }

  @Test
  void turnAndDeleteAuditFailureRollBackCommittedData() {
    long id = create();
    doThrow(new IllegalStateException("audit failure"))
        .when(audit)
        .record(owner, "CONVERSATION_TURN_CREATED", "CONVERSATION", id);
    assertThrows(IllegalStateException.class, () -> send(id, 0, "差旅"));
    assertTrue(service.detail(owner, id).turns().isEmpty());
    assertEquals(0, service.detail(owner, id).conversation().version());
    doThrow(new IllegalStateException("audit failure"))
        .when(audit)
        .record(owner, "CONVERSATION_REMOVED", "USER", uid(owner));
    assertThrows(IllegalStateException.class, () -> service.delete(owner, id));
    assertEquals(1, service.list(owner).size());
  }

  @Test
  void exportIncludesTimeVersionAndEscapesLiteralMarkdown() throws Exception {
    long id = create();
    send(id, 0, "差旅");
    var out = new ByteArrayOutputStream();
    service.export(
        owner,
        id,
        1,
        (name, size) -> {
          assertEquals("会话-" + id + ".md", name);
          return out;
        });
    String body = out.toString(StandardCharsets.UTF_8);
    assertTrue(body.contains("模拟"));
    assertTrue(body.contains("时间："));
    assertTrue(body.contains("版本：2"));
    assertTrue(body.contains("差旅制度"));
    assertThrows(
        ApiException.class,
        () ->
            service.export(
                reader,
                id,
                1,
                (name, size) -> {
                  fail("Cross-user output");
                  return out;
                }));
    assertThrows(
        ApiException.class,
        () ->
            service.export(
                owner,
                id,
                0,
                (name, size) -> {
                  fail("Stale output");
                  return out;
                }));
  }

  @Test
  void exportIoFailureDoesNotRecordSuccess() {
    long id = create();
    assertThrows(
        IOException.class,
        () ->
            service.export(
                owner,
                id,
                0,
                (name, size) ->
                    new OutputStream() {
                      public void write(int b) throws IOException {
                        throw new IOException("broken pipe");
                      }
                    }));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='CONVERSATION_EXPORTED'",
            Long.class,
            owner));
  }

  org.springframework.mock.web.MockHttpSession session(String actor) {
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, actor));
    return session;
  }

  @Test
  void disabledAccountCannotReadOrWriteAndCsrfIsRequired() throws Exception {
    long id = create();
    mvc.perform(
            post("/api/conversations")
                .with(user(owner))
                .contentType("application/json")
                .content("{\"libraryId\":" + library + ",\"title\":\"会话\"}"))
        .andExpect(status().isForbidden());
    mvc.perform(get("/api/conversations/" + id).with(user(reader)).session(session(reader)))
        .andExpect(status().isNotFound());
    jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username=?", owner);
    assertEquals(401, failure(() -> service.detail(owner, id)));
    assertEquals(401, failure(() -> service.list(owner)));
  }

  @Test
  void concurrentRetriesCreateOnlyOneTurn() throws Exception {
    long id = create();
    String key = UUID.randomUUID().toString();
    var gate = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var a =
          pool.submit(
              () -> {
                gate.await();
                return service.send(owner, id, 0, key, "差旅");
              });
      var b =
          pool.submit(
              () -> {
                gate.await();
                return service.send(owner, id, 0, key, "差旅");
              });
      gate.countDown();
      a.get(15, TimeUnit.SECONDS);
      b.get(15, TimeUnit.SECONDS);
    }
    assertEquals(1, service.detail(owner, id).turns().size());
  }
}
