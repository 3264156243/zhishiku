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
class PromptTemplateTest {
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

  @Autowired cn.zhixu.knowledge.model.PromptTemplateService prompts;
  @Autowired com.fasterxml.jackson.databind.ObjectMapper mapper;

  void makeAdmin() {
    jdbc.update("UPDATE app_user SET system_role='ADMIN' WHERE username=?", owner);
  }

  void clearPrompts() {
    jdbc.update(
        "UPDATE model_prompt_template SET"
            + " published_revision=NULL,version=0,system_prompt='',business_prompt='',change_note=''");
    jdbc.update("DELETE FROM model_prompt_revision");
  }

  @BeforeEach
  void preparePrompts() {
    clearPrompts();
    makeAdmin();
  }

  @AfterEach
  void resetPrompts() {
    clearPrompts();
  }

  cn.zhixu.knowledge.model.PromptTemplateService.Template save(long version, String label) {
    return prompts.save(
        owner,
        "QA",
        new cn.zhixu.knowledge.model.PromptTemplateService.Draft(
            version, "系统指令" + label, "业务指令" + label + " {{question}} {{context}}", label));
  }

  @Test
  void publicationStoresCompleteImmutablePairAndChangesOnlyFutureTurns() {
    assertEquals("BUILTIN", prompts.answerSnapshot().source());
    var first = save(0, "甲");
    assertNull(first.publishedRevision());
    assertEquals("BUILTIN", prompts.answerSnapshot().source());
    first = prompts.publish(owner, "QA", first.version());
    assertEquals(1, first.publishedRevision());
    long id = create();
    var turn = last(send(id, 0, "差旅"));
    var second = save(first.version(), "乙");
    assertEquals(1, prompts.answerSnapshot().revision());
    prompts.publish(owner, "QA", second.version());
    var detail = send(id, 1, "差旅");
    assertEquals(1, detail.turns().getFirst().prompt().revision());
    assertEquals(2, detail.turns().getLast().prompt().revision());
    assertEquals("PUBLISHED", turn.prompt().source());
    assertEquals("系统指令甲", prompts.getRevision(owner, "QA", 1).systemPrompt());
  }

  @Test
  void builtInTemplateIncludesQuestionAndAuthorizedContextEvenWithUnpublishedDraft() {
    save(0, "未发布草稿");
    var snapshot = prompts.answerSnapshot();
    assertEquals("BUILTIN", snapshot.source());
    assertEquals(2, snapshot.revision());
    var message = prompts.renderBusiness(snapshot, "出差 {{context}}", "[授权资料]");
    assertTrue(message.contains("出差 {{context}}"));
    assertTrue(message.contains("[授权资料]"));
    assertFalse(message.contains("未发布草稿"));
  }

  @Test
  void modelRequestBindsAuthorizedEvidenceAndSubstitutionIsNotRecursive() {
    var saved = save(0, "甲");
    prompts.publish(owner, "QA", saved.version());
    publish("限制差旅.txt", "差旅敏感无权正文");
    jdbc.update(
        "UPDATE knowledge_document SET restricted=TRUE WHERE title='限制差旅' AND library_id=?",
        library);
    var question = "差旅";
    send(create(), 0, question);
    var capture = org.mockito.ArgumentCaptor.forClass(AnswerModel.Request.class);
    verify(model).answer(capture.capture());
    var request = capture.getValue();
    assertEquals("系统指令甲", request.systemPrompt());
    assertTrue(request.businessPrompt().contains(question));
    assertFalse(request.businessPrompt().contains("敏感无权正文"));
    assertEquals(1, request.evidence().size());
    assertEquals("PUBLISHED", request.promptSource());
    String hostile = "差旅 {{context}} $1 \\";
    assertEquals(
        "业务指令甲 " + hostile + " 原始摘录",
        prompts.renderBusiness(prompts.answerSnapshot(), hostile, "原始摘录"));
  }

  @Test
  void activationRetainsDraftAndDoesNotRewriteHistoricalTurns() {
    var a = prompts.publish(owner, "QA", save(0, "甲").version());
    var b = prompts.publish(owner, "QA", save(a.version(), "乙").version());
    long id = create();
    var prior = last(send(id, 0, "差旅"));
    var active = prompts.activate(owner, "QA", b.version(), 1);
    assertEquals("系统指令乙", active.systemPrompt());
    assertEquals(1, active.publishedRevision());
    assertEquals(2, prior.prompt().revision());
    assertEquals(1, last(send(id, 1, "差旅")).prompt().revision());
    assertEquals("系统指令乙", prompts.getRevision(owner, "QA", 2).systemPrompt());
  }

  @Test
  void ordinaryMemberAndForcedPasswordAccountCannotReadOrModifyTemplates() {
    assertEquals(403, failure(() -> prompts.get(reader, "QA")));
    assertEquals(403, failure(() -> prompts.history(reader, "QA", null, 10)));
    assertEquals(
        403,
        failure(
            () ->
                prompts.save(
                    reader,
                    "QA",
                    new cn.zhixu.knowledge.model.PromptTemplateService.Draft(0, "a", "b", ""))));
    assertEquals(403, failure(() -> prompts.publish(reader, "QA", 0)));
    assertEquals(403, failure(() -> prompts.activate(reader, "QA", 0, 1)));
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    assertEquals(403, failure(() -> prompts.get(owner, "QA")));
    jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username=?", owner);
    assertEquals(401, failure(() -> prompts.get(owner, "QA")));
  }

  @Test
  void draftValidationChecksLengthsControlsScenarioAndVariables() {
    for (String system : List.of("", " ", "a".repeat(4001), "a\u0000b", "{{question}}"))
      assertEquals(
          400,
          failure(
              () ->
                  prompts.save(
                      owner,
                      "QA",
                      new cn.zhixu.knowledge.model.PromptTemplateService.Draft(
                          0, system, "{{question}}", ""))));
    for (String business : List.of("", "a".repeat(8001), "{{secret}}", "{{input}}"))
      assertEquals(
          400,
          failure(
              () ->
                  prompts.save(
                      owner,
                      "QA",
                      new cn.zhixu.knowledge.model.PromptTemplateService.Draft(
                          0, "system", business, ""))));
    assertEquals(400, failure(() -> prompts.get(owner, "OTHER")));
    assertEquals(
        400,
        failure(
            () ->
                prompts.save(
                    owner,
                    "QA",
                    new cn.zhixu.knowledge.model.PromptTemplateService.Draft(
                        0, "a", "b", "n".repeat(501)))));
    assertEquals(400, failure(() -> prompts.publish(owner, "QA", 0)));
  }

  @Test
  void writingScopeDoesNotAlterQuestionAnswerScope() {
    var writing =
        prompts.save(
            owner,
            "WRITING",
            new cn.zhixu.knowledge.model.PromptTemplateService.Draft(
                0, "写作指令", "请改写 {{input}}", "写作一版"));
    prompts.publish(owner, "WRITING", writing.version());
    assertEquals("BUILTIN", prompts.answerSnapshot().source());
    assertEquals(1, prompts.history(owner, "WRITING", null, 10).items().size());
    assertTrue(prompts.history(owner, "QA", null, 10).items().isEmpty());
  }

  @Test
  void optimisticVersionConflictsNeverOverwriteDraftOrPublishWrongVersion() {
    var saved = save(0, "甲");
    assertEquals(409, failure(() -> save(0, "乙")));
    assertEquals(409, failure(() -> prompts.publish(owner, "QA", 0)));
    assertEquals(409, failure(() -> prompts.activate(owner, "QA", 0, 1)));
    assertEquals("系统指令甲", prompts.get(owner, "QA").systemPrompt());
    assertNull(prompts.get(owner, "QA").publishedRevision());
  }

  @Test
  void repeatedSameValueSavePublishAndActivationDoNotDuplicateEvents() {
    var saved = save(0, "甲");
    assertEquals(saved.version(), save(saved.version(), "甲").version());
    var published = prompts.publish(owner, "QA", saved.version());
    assertEquals(published.version(), prompts.publish(owner, "QA", published.version()).version());
    assertEquals(
        published.version(), prompts.activate(owner, "QA", published.version(), 1).version());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_prompt_revision WHERE template_key='QA'", Integer.class));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='PROMPT_PUBLISHED'",
            Integer.class,
            owner));
  }

  @Test
  void auditFailureRollsBackDraftRevisionAndActivePointer() {
    doThrow(new IllegalStateException("audit failed"))
        .when(audit)
        .record(eq(owner), eq("PROMPT_DRAFT_SAVED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> save(0, "甲"));
    assertEquals(0, prompts.get(owner, "QA").version());
    org.mockito.Mockito.reset(audit);
    var saved = save(0, "甲");
    doThrow(new IllegalStateException("audit failed"))
        .when(audit)
        .record(eq(owner), eq("PROMPT_PUBLISHED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> prompts.publish(owner, "QA", saved.version()));
    assertNull(prompts.get(owner, "QA").publishedRevision());
    assertTrue(prompts.history(owner, "QA", null, 10).items().isEmpty());
  }

  @Test
  void auditActivationFailureRollsBackPointerAndVersion() {
    var a = prompts.publish(owner, "QA", save(0, "甲").version());
    var b = prompts.publish(owner, "QA", save(a.version(), "乙").version());
    doThrow(new IllegalStateException("audit failed"))
        .when(audit)
        .record(eq(owner), eq("PROMPT_VERSION_ACTIVATED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> prompts.activate(owner, "QA", b.version(), 1));
    assertEquals(2, prompts.get(owner, "QA").publishedRevision());
    assertEquals(b.version(), prompts.get(owner, "QA").version());
  }

  @Test
  void historyPaginatesAndRejectsUnknownRevision() {
    long version = 0;
    for (int i = 0; i < 4; i++)
      version = prompts.publish(owner, "QA", save(version, "版" + i).version()).version();
    var first = prompts.history(owner, "QA", null, 2);
    assertEquals(List.of(4L, 3L), first.items().stream().map(x -> x.revision()).toList());
    assertEquals(3, first.nextBefore());
    assertEquals(
        List.of(2L, 1L),
        prompts.history(owner, "QA", first.nextBefore(), 2).items().stream()
            .map(x -> x.revision())
            .toList());
    assertEquals(404, failure(() -> prompts.getRevision(owner, "QA", 99)));
    assertEquals(400, failure(() -> prompts.history(owner, "QA", 0L, 10)));
    assertEquals(400, failure(() -> prompts.history(owner, "QA", null, 51)));
  }

  @Test
  void concurrentSavesAndPublicationsHaveSingleWinner() throws Exception {
    var pool = Executors.newFixedThreadPool(2);
    try {
      var gate = new CountDownLatch(1);
      var tasks = new ArrayList<Future<Integer>>();
      for (String label : List.of("甲", "乙"))
        tasks.add(
            pool.submit(
                () -> {
                  gate.await();
                  try {
                    save(0, label);
                    return 200;
                  } catch (ApiException failure) {
                    return failure.status;
                  }
                }));
      gate.countDown();
      assertEquals(
          List.of(200, 409),
          tasks.stream()
              .map(
                  f -> {
                    try {
                      return f.get(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                      throw new RuntimeException(e);
                    }
                  })
              .sorted()
              .toList());
      long version = prompts.get(owner, "QA").version();
      var publishGate = new CountDownLatch(1);
      tasks.clear();
      for (int i = 0; i < 2; i++)
        tasks.add(
            pool.submit(
                () -> {
                  publishGate.await();
                  try {
                    prompts.publish(owner, "QA", version);
                    return 200;
                  } catch (ApiException failure) {
                    return failure.status;
                  }
                }));
      publishGate.countDown();
      assertEquals(
          List.of(200, 409),
          tasks.stream()
              .map(
                  f -> {
                    try {
                      return f.get(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                      throw new RuntimeException(e);
                    }
                  })
              .sorted()
              .toList());
      assertEquals(1, prompts.history(owner, "QA", null, 10).items().size());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void normalConversationResponsesAndExportsNeverExposePromptTextOrFingerprint() throws Exception {
    var saved = save(0, "secret-sentinel");
    prompts.publish(owner, "QA", saved.version());
    long id = service.create(reader, library, "成员私有问答").id();
    var result = service.send(reader, id, 0, UUID.randomUUID().toString(), "差旅");
    String response = mapper.writeValueAsString(result);
    assertFalse(response.contains("secret-sentinel"));
    assertFalse(response.contains("fingerprint"));
    assertEquals(1, result.turns().getFirst().prompt().revision());
    var output = new ByteArrayOutputStream();
    service.export(reader, id, 1, (name, length) -> output);
    assertFalse(output.toString(StandardCharsets.UTF_8).contains("secret-sentinel"));
    assertTrue(output.toString(StandardCharsets.UTF_8).contains("PUBLISHED V1"));
    assertFalse(
        jdbc.queryForList("SELECT resource_id FROM audit_event WHERE actor=?", owner)
            .toString()
            .contains("secret-sentinel"));
  }

  @Test
  void noEvidenceSkipsTemplateAndModelWhileLegacyTurnsStayUnknown() {
    long id = create();
    var turn = last(send(id, 0, "绝无命中的词"));
    assertEquals("NOT_CALLED", turn.prompt().source());
    assertNull(turn.prompt().revision());
    verify(model, never()).answer(any(AnswerModel.Request.class));
    jdbc.update(
        "UPDATE conversation_turn SET prompt_source=NULL,prompt_revision=NULL WHERE id=?",
        turn.id());
    assertEquals("NOT_RECORDED", last(service.detail(owner, id)).prompt().source());
  }

  @Test
  void corruptedPublishedTemplateRejectsModelInvocationWithoutSavingTurn() {
    var saved = save(0, "甲");
    prompts.publish(owner, "QA", saved.version());
    jdbc.update(
        "UPDATE model_prompt_revision SET business_prompt='mutated' WHERE template_key='QA'");
    long id = create();
    assertEquals(409, failure(() -> send(id, 0, "差旅")));
    assertTrue(service.detail(owner, id).turns().isEmpty());
    verify(model, never()).answer(any(AnswerModel.Request.class));
  }

  @Test
  void httpEndpointsRequireCurrentAdminSessionAndCsrf() throws Exception {
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    String url = "/api/admin/prompt-templates/QA";
    mvc.perform(get(url).session(session).with(user(owner))).andExpect(status().isOk());
    mvc.perform(get(url).session(session).with(user(reader))).andExpect(status().isForbidden());
    mvc.perform(
            put(url)
                .session(session)
                .with(user(owner))
                .contentType("application/json")
                .content(
                    "{\"version\":0,\"systemPrompt\":\"a\",\"businessPrompt\":\"b\",\"changeNote\":\"\"}"))
        .andExpect(status().isForbidden());
    mvc.perform(get(url)).andExpect(status().isUnauthorized());
    for (String invalid : List.of("0.5", "\"0\"", "null", "-1", "9223372036854775808")) {
      mvc.perform(
              put(url)
                  .session(session)
                  .with(user(owner))
                  .with(csrf())
                  .contentType("application/json")
                  .content(
                      "{\"version\":"
                          + invalid
                          + ",\"systemPrompt\":\"a\",\"businessPrompt\":\"b\",\"changeNote\":\"\"}"))
          .andExpect(status().isBadRequest());
      mvc.perform(
              post(url + "/publish")
                  .session(session)
                  .with(user(owner))
                  .with(csrf())
                  .contentType("application/json")
                  .content("{\"version\":" + invalid + "}"))
          .andExpect(status().isBadRequest());
      mvc.perform(
              post(url + "/activate")
                  .session(session)
                  .with(user(owner))
                  .with(csrf())
                  .contentType("application/json")
                  .content("{\"version\":0,\"revision\":" + invalid + "}"))
          .andExpect(status().isBadRequest());
    }
    mvc.perform(
            put(url)
                .session(session)
                .with(user(owner))
                .with(csrf())
                .contentType("application/json")
                .content(
                    "{\"version\":0,\"systemPrompt\":123,\"businessPrompt\":\"b\",\"changeNote\":\"\"}"))
        .andExpect(status().isBadRequest());
    assertEquals(0, prompts.get(owner, "QA").version());
  }

  @Test
  void conversationRetryKeepsOriginalPromptBindingAfterNewPublication() {
    var a = prompts.publish(owner, "QA", save(0, "甲").version());
    long id = create();
    String request = UUID.randomUUID().toString();
    var first = service.send(owner, id, 0, request, "差旅");
    prompts.publish(owner, "QA", save(a.version(), "乙").version());
    var retry = service.send(owner, id, 0, request, "差旅");
    assertEquals(first, retry);
    assertEquals(1, retry.turns().getFirst().prompt().revision());
    verify(model, times(1)).answer(any(AnswerModel.Request.class));
  }

  @Test
  void requestUsesCapturedPairWhenPublishedPointerChangesDuringModelCall() {
    var a = prompts.publish(owner, "QA", save(0, "甲").version());
    var b = prompts.publish(owner, "QA", save(a.version(), "乙").version());
    prompts.activate(owner, "QA", b.version(), 1);
    org.mockito.Mockito.doAnswer(
            call -> {
              var request = (AnswerModel.Request) call.getArgument(0);
              assertEquals("系统指令甲", request.systemPrompt());
              assertTrue(request.businessPrompt().startsWith("业务指令甲"));
              prompts.activate(owner, "QA", prompts.get(owner, "QA").version(), 2);
              return "模拟稳定响应";
            })
        .when(model)
        .answer(any(AnswerModel.Request.class));
    var turn = last(send(create(), 0, "差旅"));
    assertEquals(1, turn.prompt().revision());
    assertEquals(2, prompts.answerSnapshot().revision());
  }
}
