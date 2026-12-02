package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.conversation.*;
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

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ConversationEvidenceTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired DocumentMetadataService metadata;
  @Autowired ConversationService service;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  @MockitoSpyBean AnswerModel model;
  @Autowired ConversationFeedbackService feedback;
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
    for (String actor : List.of(owner, reader, outsider)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", actor);
      jdbc.update("DELETE FROM app_user WHERE username=?", actor);
    }
  }

  long publish(String filename, String body) {
    long id = content.upload(owner, library, filename, body.getBytes(StandardCharsets.UTF_8));
    content.transition(owner, id, 0, "submit");
    content.transition(reader, id, 1, "approve");
    return id;
  }

  ConversationService.Turn last(ConversationService.Detail d) {
    return d.turns().getLast();
  }

  @Test
  void emptyEvidenceRefusesWithoutCallingModelOrFabricatingCitations() {
    var turn = last(send(create(), 0, "绝无命中的主题"));
    assertEquals("NO_EVIDENCE", turn.evidenceAssessment().state());
    assertEquals(0L, turn.evidenceAssessment().matchedAtRetrieval());
    assertEquals(0, turn.evidenceAssessment().availableCount());
    assertEquals("NOT_EVALUATED", turn.evidenceAssessment().conflictAssessment());
    assertTrue(turn.answer().contains("没有找到能回答这个问题的资料"));
    assertTrue(turn.evidence().isEmpty());
    verify(model, never()).answer();
  }

  @Test
  void retrievalSnapshotCountsOnlyAuthorizedPublishedActiveDocumentsAndCapsSelection() {
    for (int i = 0; i < 4; i++) publish("差旅补充" + i + ".txt", "差旅报销补充" + i);
    content.upload(owner, library, "差旅草稿.txt", "差旅草稿".getBytes(StandardCharsets.UTF_8));
    long hidden = publish("差旅限制.txt", "差旅限制");
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", hidden);
    var t = last(send(create(), 0, "差旅"));
    assertEquals(5L, t.evidenceAssessment().matchedAtRetrieval());
    assertEquals(3, t.evidence().size());
    assertTrue(t.evidenceAssessment().selectionLimited());
    assertEquals("RETRIEVED", t.evidenceAssessment().state());
    assertEquals("NOT_EVALUATED", t.evidenceAssessment().conflictAssessment());
  }

  @Test
  void legacyRowsRetainUnknownCountWithoutReconstructingHistory() {
    long id = create();
    var t = last(send(id, 0, "差旅"));
    jdbc.update("UPDATE conversation_turn SET matched_at_retrieval=NULL WHERE id=?", t.id());
    var read = last(service.detail(owner, id));
    assertNull(read.evidenceAssessment().matchedAtRetrieval());
    assertNull(read.evidenceAssessment().selectionLimited());
    assertNull(read.retryOfTurnId());
    assertEquals("RETRIEVED", read.evidenceAssessment().state());
    assertEquals(1, read.evidenceAssessment().availableCount());
  }

  @Test
  void selectedRealProtocolSourcesPersistExactTimesAndHideThemAfterRevocation() {
    // Exercise the external protocol boundary without making a provider request or asserting
    // quality.
    doReturn(false).when(model).simulated();
    Instant from = Instant.parse("2020-01-01T00:00:00.123456Z");
    Instant until = Instant.parse("2099-01-01T00:00:00.234567Z");
    Instant updated = Instant.parse("2021-02-03T04:05:06.345678Z");
    assertEquals(
        1,
        jdbc.update(
            "UPDATE document_metadata SET effective_from=?,expires_at=?,updated_at=? WHERE"
                + " document_id=?",
            java.sql.Timestamp.from(from),
            java.sql.Timestamp.from(until),
            java.sql.Timestamp.from(updated),
            document));
    Instant before = Instant.now().minusSeconds(1);
    long id = create();
    var turn = last(send(id, 0, "差旅"));
    var snapshot = turn.evidence().getFirst().timing();
    assertNotNull(snapshot);
    assertEquals(from, snapshot.effectiveFrom());
    assertEquals(until, snapshot.expiresAt());
    assertEquals(updated, snapshot.metadataUpdatedAt());
    assertFalse(snapshot.retrievedAt().isBefore(before));
    assertFalse(snapshot.retrievedAt().isAfter(Instant.now()));
    var request = org.mockito.ArgumentCaptor.forClass(AnswerModel.Request.class);
    verify(model).complete(anyString(), request.capture());
    assertTrue(
        request
            .getValue()
            .businessPrompt()
            .contains("\"effectiveFrom\":\"2020-01-01T00:00:00.123456Z\""));
    assertTrue(request.getValue().businessPrompt().contains("\"documentVersion\":2"));
    assertEquals(turn, last(service.detail(owner, id)));
    jdbc.update(
        "UPDATE knowledge_document SET restricted=TRUE,version=version+1 WHERE id=?", document);
    var hidden = last(service.detail(owner, id)).evidence().getFirst();
    assertTrue(hidden.unavailable());
    assertNull(hidden.timing());
    assertNull(hidden.documentId());
  }

  @Test
  void capturedTemporalMetadataDoesNotBypassSourceVersionRevalidation() {
    doReturn(false).when(model).simulated();
    long id = create();
    var captured =
        service.captureWebRetrieval(owner, id, 0, UUID.randomUUID().toString(), "差旅", null);
    var prepared =
        service.finishWebRetrieval(
            owner,
            captured,
            new cn.zhixu.knowledge.search.HybridAnswerRetrieval.QueryVector(
                captured.query(), null));
    var generated = service.generateWeb(owner, prepared);
    var request = org.mockito.ArgumentCaptor.forClass(AnswerModel.Request.class);
    verify(model).complete(anyString(), request.capture());
    assertTrue(request.getValue().businessPrompt().contains("\"retrievedAt\""));
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    assertEquals(409, failure(() -> service.commitWeb(owner, prepared, generated, () -> {})));
    assertTrue(service.detail(owner, id).turns().isEmpty());
  }

  @Test
  void partiallyUnavailableSourcesRedactWholeAnswerAndHistoricalTotal() {
    publish("差旅另一个来源.txt", "差旅第二份资料");
    long id = create();
    var t = last(send(id, 0, "差旅"));
    jdbc.update("UPDATE conversation_turn SET answer='unsafe answer sentinel' WHERE id=?", t.id());
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    var read = last(service.detail(owner, id));
    assertEquals("PARTIALLY_UNAVAILABLE", read.evidenceAssessment().state());
    assertEquals(1, read.evidenceAssessment().availableCount());
    assertEquals(2, read.evidenceAssessment().selectedCount());
    assertNull(read.evidenceAssessment().matchedAtRetrieval());
    assertNull(read.evidenceAssessment().selectionLimited());
    assertFalse(read.answer().contains("sentinel"));
    var hidden =
        read.evidence().stream()
            .filter(ConversationService.Evidence::unavailable)
            .findFirst()
            .orElseThrow();
    assertNull(hidden.documentId());
    assertNull(hidden.title());
    assertNull(hidden.snippet());
  }

  @Test
  void naturalExpiryAndRestorationRecomputeStatusWithoutChangingStoredTurn() {
    long id = create();
    var t = last(send(id, 0, "差旅"));
    jdbc.update(
        "UPDATE document_metadata SET expires_at=? WHERE document_id=?",
        java.sql.Timestamp.from(Instant.now().plusSeconds(2)),
        document);
    org.awaitility.Awaitility.await()
        .atMost(java.time.Duration.ofSeconds(5))
        .until(
            () ->
                last(service.detail(owner, id)).evidenceAssessment().state().equals("UNAVAILABLE"));
    assertEquals(1, service.detail(owner, id).conversation().version());
    jdbc.update("UPDATE document_metadata SET expires_at=NULL WHERE document_id=?", document);
    assertEquals(t, last(service.detail(owner, id)));
  }

  @Test
  void supersededAndDerivedSourceConstraintsInvalidateAssessment() {
    long id = create();
    send(id, 0, "差旅");
    long next = publish("差旅新制度.txt", "差旅新制度");
    jdbc.update(
        "UPDATE document_metadata SET replacement_document_id=? WHERE document_id=?",
        next,
        document);
    assertEquals("UNAVAILABLE", last(service.detail(owner, id)).evidenceAssessment().state());
    jdbc.update(
        "UPDATE document_metadata SET replacement_document_id=NULL WHERE document_id=?", document);
    jdbc.update(
        "INSERT INTO"
            + " document_provenance_source(document_id,source_document_id,source_library_id,source_version,dependency_kind)"
            + " VALUES (?,?,?,?,?)",
        document,
        Long.MAX_VALUE,
        library,
        0,
        "REQUIRED");
    assertEquals("UNAVAILABLE", last(service.detail(owner, id)).evidenceAssessment().state());
  }

  @Test
  void retryAppendsImmutableTurnAndPreservesOriginalFeedback() {
    long id = create();
    var old = last(send(id, 0, "差旅"));
    var original = jdbc.queryForMap("SELECT * FROM conversation_turn WHERE id=?", old.id());
    feedback.save(owner, id, old.id(), 1, 0, "HELPFUL", "NONE", "原轮反馈");
    var retried = service.retry(owner, id, old.id(), 1, UUID.randomUUID().toString());
    assertEquals(2, retried.turns().size());
    assertEquals(2, retried.conversation().version());
    assertEquals(old.id(), last(retried).retryOfTurnId());
    assertEquals(old.question(), last(retried).question());
    assertEquals(
        original, jdbc.queryForMap("SELECT * FROM conversation_turn WHERE id=?", old.id()));
    assertEquals("原轮反馈", feedback.get(owner, id, old.id(), null).current().comment());
    assertEquals("EMPTY", feedback.get(owner, id, last(retried).id(), null).current().state());
  }

  @Test
  void retryOldInvalidEvidenceUsesCurrentAuthorizedSearchAndVersion() {
    long id = create();
    var old = last(send(id, 0, "差旅"));
    jdbc.update(
        "UPDATE knowledge_document SET restricted=TRUE,version=version+1 WHERE id=?", document);
    long fresh = publish("差旅更新.txt", "差旅当前资料");
    var result = service.retry(owner, id, old.id(), 1, UUID.randomUUID().toString());
    assertEquals("UNAVAILABLE", result.turns().getFirst().evidenceAssessment().state());
    assertEquals("RETRIEVED", last(result).evidenceAssessment().state());
    assertEquals(fresh, last(result).evidence().getFirst().documentId());
    assertEquals(1L, last(result).evidenceAssessment().matchedAtRetrieval());
  }

  @Test
  void noEvidenceCanBeRetriedAfterKnowledgeAddedWithoutRewritingRefusal() {
    long id = create();
    var old = last(send(id, 0, "航海"));
    publish("航海指南.txt", "航海操作指南");
    var result = service.retry(owner, id, old.id(), 1, UUID.randomUUID().toString());
    assertEquals(old, result.turns().getFirst());
    assertEquals("RETRIEVED", last(result).evidenceAssessment().state());
  }

  @Test
  void retriesCannotCrossConversationOrUserEvenForAdmin() {
    long id = create();
    var t = last(send(id, 0, "差旅"));
    long other = create();
    for (String actor : List.of(reader, outsider))
      assertEquals(
          404, failure(() -> service.retry(actor, id, t.id(), 1, UUID.randomUUID().toString())));
    assertEquals(
        404, failure(() -> service.retry(owner, other, t.id(), 0, UUID.randomUUID().toString())));
    assertEquals(
        404,
        failure(() -> service.retry(owner, id, Long.MAX_VALUE, 1, UUID.randomUUID().toString())));
    jdbc.update("DELETE FROM library_member WHERE library_id=? AND user_id=?", library, uid(owner));
    assertEquals(
        404, failure(() -> service.retry(owner, id, t.id(), 1, UUID.randomUUID().toString())));
  }

  @Test
  void requestKeysBindOriginalQuestionAndRetryParentAndDoNotReplayAcrossEndpoints() {
    long id = create();
    String key = UUID.randomUUID().toString();
    var original = last(service.send(owner, id, 0, key, "差旅"));
    assertEquals(409, failure(() -> service.retry(owner, id, original.id(), 1, key)));
    String retryKey = UUID.randomUUID().toString();
    var result = service.retry(owner, id, original.id(), 1, retryKey);
    assertEquals(result, service.retry(owner, id, original.id(), 1, retryKey));
    assertEquals(409, failure(() -> service.send(owner, id, 1, retryKey, "差旅")));
    assertEquals(409, failure(() -> service.retry(owner, id, last(result).id(), 2, retryKey)));
    assertEquals(400, failure(() -> service.retry(owner, id, original.id(), 2, "bad-key")));
  }

  @Test
  void archivedVersionAndMaximumTurnsAreEnforcedOnRetry() {
    long id = create();
    var t = last(send(id, 0, "差旅"));
    assertEquals(
        409, failure(() -> service.retry(owner, id, t.id(), 0, UUID.randomUUID().toString())));
    service.update(owner, id, 1, "归档", "ARCHIVED");
    assertEquals(
        409, failure(() -> service.retry(owner, id, t.id(), 2, UUID.randomUUID().toString())));
    service.update(owner, id, 2, "恢复", "ACTIVE");
    for (int i = 1; i < 50; i++)
      jdbc.update(
          "INSERT INTO"
              + " conversation_turn(conversation_id,request_key,question,answer,engine,strategy,evidence_json)"
              + " VALUES (?,?,?,?,?,?,?)",
          id,
          UUID.randomUUID().toString(),
          "测试",
          "模拟",
          "mock-v1",
          "test",
          "[]");
    assertEquals(
        409, failure(() -> service.retry(owner, id, t.id(), 3, UUID.randomUUID().toString())));
    assertEquals(50, service.detail(owner, id).turns().size());
  }

  @Test
  void retryAuditFailureRollsBackMessageAndConversationVersion() {
    long id = create();
    var t = last(send(id, 0, "差旅"));
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(owner, "CONVERSATION_EVIDENCE_RETRIED", "CONVERSATION", id);
    assertThrows(
        IllegalStateException.class,
        () -> service.retry(owner, id, t.id(), 1, UUID.randomUUID().toString()));
    var current = service.detail(owner, id);
    assertEquals(1, current.turns().size());
    assertEquals(1, current.conversation().version());
  }

  @Test
  void concurrentSameRequestAppendsOnlyOneRetry() throws Exception {
    long id = create();
    var t = last(send(id, 0, "差旅"));
    String key = UUID.randomUUID().toString();
    var gate = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var a =
          pool.submit(
              () -> {
                gate.await();
                return service.retry(owner, id, t.id(), 1, key);
              });
      var b =
          pool.submit(
              () -> {
                gate.await();
                return service.retry(owner, id, t.id(), 1, key);
              });
      gate.countDown();
      assertEquals(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
    }
    assertEquals(2, service.detail(owner, id).turns().size());
  }

  @Test
  void exportUsesCurrentAssessmentAndRedactsInvalidAnswer() throws Exception {
    long id = create();
    var t = last(send(id, 0, "差旅"));
    jdbc.update("UPDATE conversation_turn SET answer='export secret sentinel' WHERE id=?", t.id());
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    var out = new ByteArrayOutputStream();
    service.export(owner, id, 1, (name, size) -> out);
    String body = out.toString(StandardCharsets.UTF_8);
    assertTrue(body.contains("历史引用全部不可用"));
    assertFalse(body.contains("sentinel"));
    assertFalse(body.contains("差旅制度"));
    assertFalse(body.contains("检索当时授权命中"));
    assertTrue(body.contains("未进行证据充分性和语义冲突判断"));
  }

  @Test
  void retryEndpointRequiresCsrfAndCurrentAccountState() throws Exception {
    long id = create();
    var t = last(send(id, 0, "差旅"));
    String url = "/api/conversations/" + id + "/turns/" + t.id() + "/retry";
    mvc.perform(
            post(url)
                .with(user(owner))
                .contentType("application/json")
                .content("{\"version\":1,\"requestId\":\"" + UUID.randomUUID() + "\"}"))
        .andExpect(status().isForbidden());
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    assertEquals(
        403, failure(() -> service.retry(owner, id, t.id(), 1, UUID.randomUUID().toString())));
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE username=?", owner);
    assertEquals(
        401, failure(() -> service.retry(owner, id, t.id(), 1, UUID.randomUUID().toString())));
  }
}
