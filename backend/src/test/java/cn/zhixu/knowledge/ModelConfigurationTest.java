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
class ModelConfigurationTest {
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
    prepareConfiguration();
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

  @Autowired cn.zhixu.knowledge.model.ModelConfigurationService configs;
  @Autowired com.fasterxml.jackson.databind.ObjectMapper mapper;
  static final String BASE = "/api/admin/model-configuration";

  void resetConfiguration() {
    jdbc.update(
        "UPDATE model_configuration SET"
            + " published_revision=NULL,version=0,top_k=3,search_mode='fulltext',temperature=0,context_budget=16000,change_note=''");
    jdbc.update("DELETE FROM model_configuration_revision");
  }

  void prepareConfiguration() {
    resetConfiguration();
    jdbc.update("UPDATE app_user SET system_role='ADMIN' WHERE username=?", owner);
  }

  @AfterEach
  void cleanConfiguration() {
    resetConfiguration();
  }

  cn.zhixu.knowledge.model.ModelConfigurationService.Configuration save(
      int top, String mode, int budget) {
    return configs.save(
        owner,
        new cn.zhixu.knowledge.model.ModelConfigurationService.Draft(
            configs.get(owner).version(),
            new cn.zhixu.knowledge.model.ModelConfigurationService.Parameters(
                top, mode, new java.math.BigDecimal("0.25"), budget),
            "配置" + top));
  }

  void publish(int top, String mode, int budget) {
    var draft = save(top, mode, budget);
    configs.publish(owner, draft.version());
  }

  @Test
  void defaultsAndDraftDoNotChangeRuntimeUntilPublication() {
    for (int i = 0; i < 4; i++) publish("差旅" + i + ".txt", "差旅资料" + i);
    long id = create();
    var first = last(send(id, 0, "差旅"));
    assertEquals(3, first.evidence().size());
    assertEquals("BUILTIN", first.configuration().source());
    save(1, "fulltext", 16000);
    assertEquals(3, last(send(id, 1, "差旅")).evidence().size());
    configs.publish(owner, configs.get(owner).version());
    var result = service.detail(owner, id);
    var third = last(send(id, 2, "差旅"));
    assertEquals(1, third.evidence().size());
    assertEquals(1, third.configuration().revision());
    assertEquals("BUILTIN", result.turns().getFirst().configuration().source());
  }

  @Test
  void activationRestoresCompletePairAndPreservesDraft() {
    publish(1, "exact", 2048);
    publish(5, "fulltext", 64000);
    var draft = save(7, "exact", 8000);
    configs.activate(owner, draft.version(), 1);
    assertEquals(7, configs.get(owner).parameters().topK());
    var runtime = configs.snapshot(owner);
    assertEquals(1, runtime.parameters().topK());
    assertEquals("exact", runtime.parameters().searchMode());
    assertEquals(2048, runtime.parameters().contextBudget());
    assertEquals(0, new java.math.BigDecimal("0.25").compareTo(runtime.parameters().temperature()));
  }

  @Test
  void accountAndRoleChecksApplyToAllOperations() {
    assertEquals(403, failure(() -> configs.get(reader)));
    assertEquals(403, failure(() -> configs.history(reader, null, 10)));
    assertEquals(403, failure(() -> configs.publish(reader, 0)));
    assertEquals(403, failure(() -> configs.activate(reader, 0, 1)));
    assertEquals(403, failure(() -> configs.getRevision(reader, 1)));
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    assertEquals(403, failure(() -> configs.get(owner)));
    jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username=?", owner);
    assertEquals(401, failure(() -> configs.snapshot(owner)));
  }

  @Test
  void parametersValidateRangesDecimalsAndControlCharacters() {
    for (int top : List.of(0, 51)) assertEquals(400, failure(() -> save(top, "fulltext", 16000)));
    for (int budget : List.of(2047, 64001))
      assertEquals(400, failure(() -> save(3, "fulltext", budget)));
    assertEquals(400, failure(() -> save(3, "vector", 16000)));
    for (String temp : List.of("-0.01", "2.01", "0.001"))
      assertEquals(
          400,
          failure(
              () ->
                  configs.save(
                      owner,
                      new cn.zhixu.knowledge.model.ModelConfigurationService.Draft(
                          0,
                          new cn.zhixu.knowledge.model.ModelConfigurationService.Parameters(
                              3, "fulltext", new java.math.BigDecimal(temp), 16000),
                          ""))));
    assertEquals(
        400,
        failure(
            () ->
                configs.save(
                    owner,
                    new cn.zhixu.knowledge.model.ModelConfigurationService.Draft(
                        0, configs.get(owner).parameters(), "x\u0001"))));
    assertEquals(
        400,
        failure(
            () ->
                configs.save(
                    owner,
                    new cn.zhixu.knowledge.model.ModelConfigurationService.Draft(
                        0, configs.get(owner).parameters(), "x".repeat(501)))));
  }

  @Test
  void strictHttpTypesUnsupportedFieldsCsrfAndMemberPrivacy() throws Exception {
    mvc.perform(get(BASE).sessionAttr("accountVersion", 0L).with(user(reader)))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(BASE + "/publish")
                .sessionAttr("accountVersion", 0L)
                .with(user(owner))
                .contentType("application/json")
                .content("{\"version\":0}"))
        .andExpect(status().isForbidden());
    String good =
        "{\"version\":0,\"parameters\":{\"topK\":3,\"searchMode\":\"fulltext\",\"temperature\":0,\"contextBudget\":16000},\"changeNote\":\"\"}";
    for (String value : List.of("1.5", "\"3\"", "null", "-1", "9223372036854775808")) {
      mvc.perform(
              put(BASE)
                  .sessionAttr("accountVersion", 0L)
                  .with(user(owner))
                  .with(csrf())
                  .contentType("application/json")
                  .content(good.replace("\"topK\":3", "\"topK\":" + value)))
          .andExpect(status().isBadRequest());
      mvc.perform(
              post(BASE + "/publish")
                  .sessionAttr("accountVersion", 0L)
                  .with(user(owner))
                  .with(csrf())
                  .contentType("application/json")
                  .content("{\"version\":" + value + "}"))
          .andExpect(status().isBadRequest());
    }
    for (String body :
        List.of(
            good.replace("\"temperature\":0", "\"temperature\":\"0\""),
            good.replace("\"changeNote\":\"\"", "\"changeNote\":1"),
            good.replace("\"topK\":3", "\"embeddingDimension\":1024,\"topK\":3")))
      mvc.perform(
              put(BASE)
                  .sessionAttr("accountVersion", 0L)
                  .with(user(owner))
                  .with(csrf())
                  .contentType("application/json")
                  .content(body))
          .andExpect(status().isBadRequest());
    mvc.perform(
            put(BASE)
                .sessionAttr("accountVersion", 0L)
                .with(user(owner))
                .with(csrf())
                .contentType("application/json")
                .content(good))
        .andExpect(status().isOk());
  }

  @Test
  void exactModeAndTopKBoundaryAreAppliedToAuthorizedRetrieval() {
    publish("差旅补充.txt", "差旅规则与报销");
    publish(50, "fulltext", 64000);
    var first = last(send(create(), 0, "差旅 报销"));
    assertFalse(first.evidence().isEmpty());
    publish(50, "exact", 64000);
    var second = last(send(create(), 0, "差旅 报销"));
    assertTrue(second.evidence().isEmpty());
    assertEquals(50, second.configuration().topK());
  }

  @Test
  void contextBudgetLimitsCompleteJsonAndModelReceivesBoundParameters() {
    for (int i = 0; i < 16; i++) publish("差旅预算" + i + ".txt", "差旅" + "预算资料".repeat(150) + i);
    publish(50, "fulltext", 2048);
    var turn = last(send(create(), 0, "差旅"));
    var captured = org.mockito.ArgumentCaptor.forClass(AnswerModel.Request.class);
    verify(model).answer(captured.capture());
    var request = captured.getValue();
    String encoded = assertDoesNotThrow(() -> mapper.writeValueAsString(request.evidence()));
    assertTrue(encoded.codePointCount(0, encoded.length()) <= 2048);
    assertFalse(turn.evidence().isEmpty());
    assertTrue(turn.evidence().size() < 17);
    assertTrue(turn.evidenceAssessment().selectionLimited());
    assertEquals(2048, request.contextBudget());
    assertEquals(1, request.configurationRevision());
    assertEquals(0, new java.math.BigDecimal("0.25").compareTo(request.temperature()));
  }

  @Test
  void currentAclValidityAndAccountScopeStillRestrictConfiguredSearch() {
    long restricted = publish("差旅受限.txt", "差旅受限正文");
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", restricted);
    jdbc.update(
        "INSERT INTO document_acl(document_id,user_id) VALUES (?,?)", restricted, uid(owner));
    publish(50, "fulltext", 64000);
    long id = service.create(reader, library, "成员检索").id();
    var turn = last(service.send(reader, id, 0, UUID.randomUUID().toString(), "差旅"));
    assertTrue(turn.evidence().stream().noneMatch(e -> e.documentId() == restricted));
    assertEquals(404, failure(() -> service.detail(outsider, id)));
    assertEquals(404, failure(() -> service.detail(owner, id)));
  }

  @Test
  void optimisticConflictAndDuplicateWritesDoNotAddAuditEvents() {
    var draft = save(1, "fulltext", 16000);
    assertEquals(409, failure(() -> configs.publish(owner, 0)));
    long count =
        jdbc.queryForObject("SELECT COUNT(*) FROM audit_event WHERE actor=?", Long.class, owner);
    configs.save(
        owner,
        new cn.zhixu.knowledge.model.ModelConfigurationService.Draft(
            draft.version(), draft.parameters(), draft.changeNote()));
    assertEquals(
        count,
        jdbc.queryForObject("SELECT COUNT(*) FROM audit_event WHERE actor=?", Long.class, owner));
    var active = configs.publish(owner, draft.version());
    configs.publish(owner, active.version());
    configs.activate(owner, active.version(), 1);
    assertEquals(1, configs.history(owner, null, 10).items().size());
    assertEquals(active.version(), configs.get(owner).version());
  }

  @Test
  void savePublishAndActivationAuditFailuresRollBackRealState() {
    var initial = configs.get(owner);
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("MODEL_CONFIGURATION_SAVED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> save(1, "exact", 2048));
    assertEquals(initial, configs.get(owner));
    reset(audit);
    var draft = save(1, "exact", 2048);
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("MODEL_CONFIGURATION_PUBLISHED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> configs.publish(owner, draft.version()));
    assertEquals(draft, configs.get(owner));
    assertTrue(configs.history(owner, null, 10).items().isEmpty());
    reset(audit);
    publish(1, "exact", 2048);
    publish(4, "fulltext", 16000);
    var active = configs.get(owner);
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("MODEL_CONFIGURATION_ACTIVATED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> configs.activate(owner, active.version(), 1));
    assertEquals(active, configs.get(owner));
  }

  @Test
  void historyPaginationReturnsCompleteParametersAndRejectsBadCursors() {
    for (int i = 1; i <= 12; i++) publish(i, "fulltext", 16000);
    var first = configs.history(owner, null, 10);
    assertEquals(10, first.items().size());
    var second = configs.history(owner, first.nextBefore(), 10);
    assertEquals(List.of(2L, 1L), second.items().stream().map(x -> x.revision()).toList());
    assertEquals(1, configs.getRevision(owner, 1).parameters().topK());
    assertEquals(400, failure(() -> configs.history(owner, 0L, 10)));
    assertEquals(400, failure(() -> configs.history(owner, null, 51)));
    assertEquals(404, failure(() -> configs.getRevision(owner, 100)));
  }

  @Test
  void fingerprintOrEngineMismatchBlocksUseAndActivation() {
    publish(1, "fulltext", 16000);
    jdbc.update("UPDATE model_configuration_revision SET top_k=5 WHERE revision=1");
    assertEquals(409, failure(() -> configs.snapshot(owner)));
    assertEquals(409, failure(() -> configs.activate(owner, configs.get(owner).version(), 1)));
    jdbc.update("UPDATE model_configuration_revision SET top_k=1 WHERE revision=1");
    doReturn("different-model").when(model).engine();
    assertEquals(409, failure(() -> configs.snapshot(owner)));
    assertEquals(409, failure(() -> configs.activate(owner, configs.get(owner).version(), 1)));
  }

  @Test
  void requestRetryKeepsOriginalConfigurationAfterNewPublication() {
    publish(1, "fulltext", 16000);
    long id = create();
    String request = UUID.randomUUID().toString();
    var first = service.send(owner, id, 0, request, "差旅");
    publish(5, "exact", 8000);
    var retried = service.send(owner, id, 0, request, "差旅");
    assertEquals(first, retried);
    assertEquals(1, retried.turns().getFirst().configuration().revision());
    assertEquals(2, last(send(id, 1, "差旅")).configuration().revision());
  }

  @Test
  void modelCallUsesCapturedCompleteConfigurationDuringActivation() {
    publish(1, "fulltext", 16000);
    publish(4, "exact", 8000);
    configs.activate(owner, configs.get(owner).version(), 1);
    doAnswer(
            invocation -> {
              AnswerModel.Request request = invocation.getArgument(0);
              configs.activate(owner, configs.get(owner).version(), 2);
              assertEquals(1, request.configurationRevision());
              assertEquals(16000, request.contextBudget());
              assertEquals(1, request.evidence().size());
              return "模拟快照";
            })
        .when(model)
        .answer(any(AnswerModel.Request.class));
    assertEquals(1, last(send(create(), 0, "差旅")).configuration().revision());
    assertEquals(2, configs.snapshot(owner).revision());
  }

  @Test
  void noEvidenceSkipsModelButKeepsRetrievalConfigurationAndLegacyIsUnknown() {
    publish(2, "fulltext", 16000);
    long id = create();
    var empty = last(send(id, 0, "完全无关"));
    assertEquals(1, empty.configuration().revision());
    verify(model, never()).answer(any(AnswerModel.Request.class));
    jdbc.update(
        "UPDATE conversation_turn SET"
            + " configuration_source=NULL,configuration_revision=NULL,retrieval_top_k=NULL,retrieval_mode=NULL,context_budget=NULL"
            + " WHERE id=?",
        empty.id());
    assertEquals("NOT_RECORDED", last(service.detail(owner, id)).configuration().source());
    assertNull(last(service.detail(owner, id)).configuration().topK());
  }

  @Test
  void concurrentPublicationWithSameVersionCreatesOneRevision() throws Exception {
    var draft = save(1, "fulltext", 16000);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      Callable<Integer> work =
          () -> {
            start.await();
            try {
              configs.publish(owner, draft.version());
              return 200;
            } catch (ApiException e) {
              return e.status;
            }
          };
      var one = pool.submit(work);
      var two = pool.submit(work);
      start.countDown();
      var results = List.of(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS));
      assertTrue(results.contains(200));
      assertTrue(results.contains(409));
    }
    assertEquals(1, configs.history(owner, null, 50).items().size());
  }

  @Test
  void publicTurnAndExportExposeOnlyAppliedMetadata() throws Exception {
    publish(1, "fulltext", 16000);
    long id = create();
    var detail = send(id, 0, "差旅");
    String serialized = mapper.writeValueAsString(detail);
    assertFalse(serialized.contains("fingerprint"));
    assertFalse(serialized.contains("publishedBy"));
    var out = new ByteArrayOutputStream();
    service.export(owner, id, detail.conversation().version(), (name, size) -> out);
    assertTrue(out.toString(StandardCharsets.UTF_8).contains("PUBLISHED V1"));
    assertFalse(out.toString(StandardCharsets.UTF_8).contains("最多保留3份"));
  }
}
