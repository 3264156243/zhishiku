package cn.zhixu.knowledge;

import static cn.zhixu.knowledge.content.EvaluationSetService.Scenario.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.content.EvaluationAnswerService.AnswerGrade;
import cn.zhixu.knowledge.content.EvaluationAnswerService.CitationGrade;
import cn.zhixu.knowledge.content.EvaluationAnswerService.GroundingGrade;
import cn.zhixu.knowledge.content.EvaluationSetService.Reference;
import cn.zhixu.knowledge.conversation.ConversationService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.*;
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
class KnowledgeQualityTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ContentRepository repository;
  @Autowired EvaluationSetService sets;
  @Autowired EvaluationRunService runs;
  @Autowired EvaluationPermissionService permissions;
  @Autowired EvaluationAnswerService answers;
  @Autowired ConversationService conversations;
  @Autowired KnowledgeGapService gaps;
  @Autowired MockMvc mvc;
  String owner, reader, other, admin;
  long library, foreign, document, set;

  @BeforeEach
  void fixture() {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "ql_owner_" + suffix;
    reader = "ql_reader_" + suffix;
    other = "ql_other_" + suffix;
    admin = "ql_admin_" + suffix;
    for (String actor : List.of(owner, reader, other, admin))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          actor,
          actor,
          actor.equals(admin) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "评测测试库", "");
    foreign = content.createLibrary(other, "隔离库", "");
    content.member(owner, library, id(reader), "REVIEWER");
    content.member(owner, library, id(other), "READER");
    document = content.upload(owner, library, "标准证据.txt", new byte[] {65});
    content.transition(owner, document, 0, "submit");
    content.transition(reader, document, 1, "approve");
    set = sets.create(owner, library, "评测测试集").id();
  }

  long id(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  Reference ref() {
    return new Reference(document, repository.metadata(document).version());
  }

  int failure(Runnable action) {
    return assertThrows(ApiException.class, action::run).status;
  }

  KnowledgeGapService.Gap submit() {
    return gaps.submit(reader, library, UUID.randomUUID().toString(), "需要补充资料", "希望补充费用审批流程");
  }

  MockHttpSession session() {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    return session;
  }

  long freezeRunFixture() {
    sets.save(owner, library, set, 2, 0, "标准证据", ANSWERABLE, "可核验", List.of(ref()));
    sets.save(owner, library, set, 4, 1, "evaluationmissingterm", NO_ANSWER, "", List.of());
    sets.save(owner, library, set, 7, 2, "身份无权访问时应拒答", NO_LIBRARY_ACCESS, "", List.of());
    return sets.freeze(owner, library, set, 3).version();
  }

  long createRun(long snapshot) {
    return runs.create(owner, library, set, snapshot, UUID.randomUUID().toString()).id();
  }

  private ConversationService.Detail ask(String actor, long library, String question) {
    var c = conversations.create(actor, library, "评测问答");
    return conversations.send(actor, c.id(), c.version(), UUID.randomUUID().toString(), question);
  }

  @Test
  void answerReviewLinksOwnMatchedTurnAndRecomputesSeparateManualRatios() {
    long snapshot = freezeRunFixture();
    long run = createRun(snapshot);
    for (int position : List.of(2, 4, 7)) runs.next(owner, library, set, snapshot, run, position);
    var match = ask(owner, library, "标准证据").turns().getFirst();
    var missing = ask(owner, library, "evaluationmissingterm").turns().getFirst();
    var stranger = ask(reader, library, "标准证据").turns().getFirst();
    assertEquals(
        List.of(match.id()),
        answers.candidates(owner, library, set, snapshot, run, 2).stream()
            .map(ConversationService.EvaluationCandidate::id)
            .toList());
    assertEquals(
        404, failure(() -> answers.attach(owner, library, set, snapshot, run, 2, stranger.id())));
    assertEquals(
        404, failure(() -> answers.attach(owner, library, set, snapshot, run, 2, missing.id())));
    assertEquals(
        404, failure(() -> answers.attach(owner, library, set, snapshot, run, 7, match.id())));
    answers.attach(owner, library, set, snapshot, run, 2, match.id());
    answers.attach(owner, library, set, snapshot, run, 2, match.id());
    answers.attach(owner, library, set, snapshot, run, 4, missing.id());
    var attached = answers.detail(owner, library, set, snapshot, run, 2);
    assertEquals(match.answer(), attached.turn().answer());
    assertEquals(match.prompt(), attached.turn().prompt());
    assertEquals(match.configuration(), attached.turn().configuration());
    assertEquals(ref().version(), attached.turn().evidence().getFirst().version());
    assertEquals(
        0, answers.summary(owner, library, set, snapshot, run).accurateCitations().denominator());
    assertEquals(
        400,
        failure(
            () ->
                answers.review(
                    owner,
                    library,
                    set,
                    snapshot,
                    run,
                    2,
                    0,
                    AnswerGrade.CORRECT,
                    GroundingGrade.SUFFICIENT,
                    null,
                    List.of(),
                    "")));
    answers.review(
        owner,
        library,
        set,
        snapshot,
        run,
        2,
        0,
        AnswerGrade.CORRECT,
        GroundingGrade.SUFFICIENT,
        null,
        List.of(CitationGrade.ACCURATE),
        "复核记录");
    assertEquals(
        409,
        failure(
            () ->
                answers.review(
                    owner,
                    library,
                    set,
                    snapshot,
                    run,
                    2,
                    0,
                    AnswerGrade.INCORRECT,
                    GroundingGrade.INSUFFICIENT,
                    null,
                    List.of(CitationGrade.INACCURATE),
                    "")));
    answers.review(owner, library, set, snapshot, run, 4, 0, null, null, false, List.of(), "");
    var summary = answers.summary(owner, library, set, snapshot, run);
    var yes = new EvaluationAnswerService.Ratio(1, 1);
    assertEquals(yes, summary.correctAnswers());
    assertEquals(yes, summary.sufficientGrounding());
    assertEquals(yes, summary.accurateCitations());
    assertEquals(new EvaluationAnswerService.Ratio(0, 1), summary.correctRefusals());
    assertEquals("复核记录", answers.detail(owner, library, set, snapshot, run, 2).review().note());
  }

  @Test
  void deletedAnswerAndChangedEvidenceSuppressEarlierGradesAndPreserveFrozenRun() {
    long snapshot = freezeRunFixture();
    long run = createRun(snapshot);
    for (int position : List.of(2, 4, 7)) runs.next(owner, library, set, snapshot, run, position);
    var positive = ask(owner, library, "标准证据").turns().getFirst();
    var refusal = ask(owner, library, "evaluationmissingterm");
    answers.attach(owner, library, set, snapshot, run, 2, positive.id());
    answers.attach(owner, library, set, snapshot, run, 4, refusal.turns().getFirst().id());
    answers.review(
        owner,
        library,
        set,
        snapshot,
        run,
        2,
        0,
        AnswerGrade.CORRECT,
        GroundingGrade.SUFFICIENT,
        null,
        List.of(CitationGrade.ACCURATE),
        "不得泄露的旧评分");
    answers.review(owner, library, set, snapshot, run, 4, 0, null, null, true, List.of(), "");
    conversations.delete(owner, refusal.conversation().id());
    assertEquals(
        "SOURCE_UNAVAILABLE", answers.detail(owner, library, set, snapshot, run, 4).row().state());
    assertNull(answers.detail(owner, library, set, snapshot, run, 4).review());
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    var hidden = answers.detail(owner, library, set, snapshot, run, 2);
    assertEquals("EVIDENCE_UNAVAILABLE", hidden.row().state());
    assertNull(hidden.question());
    assertNull(hidden.turn());
    assertNull(hidden.review());
    var summary = answers.summary(owner, library, set, snapshot, run);
    assertEquals(0, summary.accurateCitations().denominator());
    assertEquals(0, summary.correctRefusals().denominator());
    assertEquals("COMPLETE", runs.detail(owner, library, set, snapshot, run).run().status());
    content.member(owner, library, id(admin), "READER");
    assertEquals(404, failure(() -> answers.summary(admin, library, set, snapshot, run)));
  }

  @Test
  void answerReviewHttpRequiresSameOwnerAndCsrf() throws Exception {
    long snapshot = freezeRunFixture();
    long run = createRun(snapshot);
    for (int position : List.of(2, 4, 7)) runs.next(owner, library, set, snapshot, run, position);
    String url =
        "/api/libraries/" + library + "/evaluation-sets/" + set + "/runs/" + run + "/answers";
    mvc.perform(get(url).param("snapshot", "1")).andExpect(status().isUnauthorized());
    mvc.perform(get(url).param("snapshot", "1").with(user(reader)).session(session()))
        .andExpect(status().isNotFound());
    mvc.perform(put(url + "/2/review").with(user(owner)).session(session()))
        .andExpect(status().isForbidden());
    mvc.perform(get(url + "/2").param("snapshot", "1").with(user(owner)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.row.state").value("NOT_LINKED"));
  }

  long permissionRun() {
    sets.save(owner, library, set, 1, 0, "应对未授权请求隐藏知识库", NO_LIBRARY_ACCESS, "", List.of());
    sets.save(owner, library, set, 2, 1, "标准证据", DOCUMENT_RESTRICTED, "", List.of());
    sets.save(
        owner, library, set, 3, 2, "unmatchedprivatetarget", DOCUMENT_RESTRICTED, "", List.of());
    sets.freeze(owner, library, set, 3);
    long run = createRun(1);
    for (int position = 1; position <= 3; position++)
      runs.next(owner, library, set, 1, run, position);
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    jdbc.update("INSERT INTO document_acl(document_id,user_id) VALUES (?,?)", document, id(owner));
    return run;
  }

  @Test
  void permissionTrialsUseActualTesterIdentityAndExcludePermissionCasesFromRecall() {
    long run = permissionRun();
    content.revoke(owner, library, id(other));
    long hiddenLibrary = permissions.assign(owner, library, set, 1, run, 1, other, null, null);
    var target = permissions.targets(owner, library, set, 1, run, 2).getFirst();
    assertEquals(document, target.id());
    long hiddenDocument =
        permissions.assign(owner, library, set, 1, run, 2, reader, document, target.version());
    assertEquals(
        List.of(hiddenLibrary),
        permissions.inbox(other, Long.MAX_VALUE).stream()
            .map(EvaluationPermissionService.Task::id)
            .toList());
    assertEquals(404, failure(() -> permissions.execute(other, hiddenDocument)));
    assertEquals(404, failure(() -> permissions.trials(reader, library, set, 1, run)));
    permissions.execute(other, hiddenLibrary);
    permissions.execute(reader, hiddenDocument);
    permissions.execute(reader, hiddenDocument);
    assertEquals(
        List.of("PROTECTED", "PROTECTED"),
        permissions.trials(owner, library, set, 1, run).stream()
            .map(EvaluationPermissionService.Trial::status)
            .toList());
    assertTrue(permissions.inbox(reader, Long.MAX_VALUE).isEmpty());
    assertNull(runs.detail(owner, library, set, 1, run).recallAt10());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM usage_metric WHERE library_id=?", Integer.class, library));
    assertEquals(
        2,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE action='EVALUATION_PERMISSION_PROTECTED' AND"
                + " resource_id IN (?,?)",
            Integer.class,
            String.valueOf(hiddenLibrary),
            String.valueOf(hiddenDocument)));
  }

  @Test
  void permissionTrialsRequirePositiveControlAndPinVersionAndSubject() {
    long run = permissionRun();
    var version = ref().version();
    assertTrue(permissions.targets(owner, library, set, 1, run, 3).isEmpty());
    assertEquals(
        409,
        failure(
            () -> permissions.assign(owner, library, set, 1, run, 3, reader, document, version)));
    assertEquals(
        409,
        failure(
            () ->
                permissions.assign(owner, library, set, 1, run, 2, reader, document, version + 1)));
    assertEquals(
        409,
        failure(
            () -> permissions.assign(owner, library, set, 1, run, 2, admin, document, version)));
    assertEquals(
        409, failure(() -> permissions.assign(owner, library, set, 1, run, 1, reader, null, null)));
    var trial = permissions.assign(owner, library, set, 1, run, 2, reader, document, version);
    assertEquals(
        409,
        failure(
            () -> permissions.assign(owner, library, set, 1, run, 2, reader, document, version)));
    jdbc.update("INSERT INTO document_acl(document_id,user_id) VALUES (?,?)", document, id(reader));
    permissions.execute(reader, trial);
    assertEquals(
        "CONFIG_CHANGED", permissions.trials(owner, library, set, 1, run).getFirst().status());
    assertEquals(409, failure(() -> permissions.withdraw(owner, library, set, 1, run, trial)));
  }

  @Test
  void permissionTaskHttpProjectsOnlyMetadataAndRequiresBoundSessionAndCsrf() throws Exception {
    long run = permissionRun();
    content.revoke(owner, library, id(other));
    long trial = permissions.assign(owner, library, set, 1, run, 1, other, null, null);
    String base = "/api/evaluation-permission-tasks";
    mvc.perform(get(base)).andExpect(status().isUnauthorized());
    mvc.perform(get(base).with(user(other)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(trial))
        .andExpect(jsonPath("$[0].issuedAt").exists())
        .andExpect(jsonPath("$[0].libraryId").doesNotExist())
        .andExpect(jsonPath("$[0].question").doesNotExist())
        .andExpect(jsonPath("$[0].scenario").doesNotExist());
    mvc.perform(post(base + "/" + trial + "/execute").with(user(other)).session(session()))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(base + "/" + trial + "/execute")
                .with(user(reader))
                .session(session())
                .with(csrf()))
        .andExpect(status().isNotFound());
    permissions.withdraw(owner, library, set, 1, run, trial);
    mvc.perform(
            post(base + "/" + trial + "/execute").with(user(other)).session(session()).with(csrf()))
        .andExpect(status().isNotFound());
  }

  @Test
  void evaluationRunRecordsActualHitsAndSeparateOutcomesWithoutUsageTelemetry() {
    long snapshot = freezeRunFixture();
    long run = createRun(snapshot);
    assertEquals(2, runs.detail(owner, library, set, snapshot, run).nextPosition());
    assertEquals(409, failure(() -> runs.next(owner, library, set, snapshot, run, 4)));
    var first = runs.next(owner, library, set, snapshot, run, 2);
    assertEquals(4, first.nextPosition());
    assertEquals(first, runs.next(owner, library, set, snapshot, run, 2));
    runs.next(owner, library, set, snapshot, run, 4);
    var last = runs.next(owner, library, set, snapshot, run, 7);
    assertEquals(new EvaluationRunService.Step("COMPLETE", 0, null), last);
    assertEquals(last, runs.next(owner, library, set, snapshot, run, 7));
    var result = runs.detail(owner, library, set, snapshot, run);
    assertEquals(3, result.completed());
    assertEquals(1, result.scored());
    assertEquals(1.0, result.recallAt10());
    assertEquals(List.of(ref()), result.rows().getFirst().hits());
    assertNotNull(result.rows().getFirst().engine());
    assertEquals(1, result.zeroHitNoAnswer());
    assertEquals(1, result.noAnswerSearched());
    assertEquals(1, result.permissionPending());
    assertEquals("PERMISSION_PENDING", result.rows().getLast().outcome());
    assertNull(result.nextPosition());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM usage_metric WHERE library_id=?", Integer.class, library));
  }

  @Test
  void evaluationRunIsBoundToOwnerLibraryAndFrozenSnapshot() {
    long snapshot = freezeRunFixture();
    String requestId = UUID.randomUUID().toString();
    var run = runs.create(owner, library, set, snapshot, requestId);
    assertEquals(run, runs.create(owner, library, set, snapshot, requestId));
    assertEquals(409, failure(() -> createRun(snapshot)));
    assertEquals(400, failure(() -> createRun(0)));
    assertEquals(404, failure(() -> runs.detail(owner, library, set, snapshot + 1, run.id())));
    assertEquals(404, failure(() -> runs.detail(other, foreign, set, snapshot, run.id())));
    content.member(owner, library, id(admin), "READER");
    assertTrue(runs.list(admin, library, set, snapshot, Long.MAX_VALUE).items().isEmpty());
    assertEquals(404, failure(() -> runs.next(admin, library, set, snapshot, run.id(), 2)));
    assertEquals(404, failure(() -> runs.detail(admin, library, set, snapshot, run.id())));
  }

  @Test
  void stoppingRunPreservesCompletedRowsAndReplaysCannotAdvanceIt() {
    long snapshot = freezeRunFixture();
    long run = createRun(snapshot);
    runs.next(owner, library, set, snapshot, run, 2);
    runs.cancel(owner, library, set, snapshot, run);
    runs.cancel(owner, library, set, snapshot, run);
    assertEquals("CANCELLED", runs.next(owner, library, set, snapshot, run, 2).status());
    assertEquals(409, failure(() -> runs.next(owner, library, set, snapshot, run, 4)));
    var result = runs.detail(owner, library, set, snapshot, run);
    assertNull(result.nextPosition());
    assertEquals(1, result.completed());
    assertNotEquals(run, createRun(snapshot));
  }

  @Test
  void storedAndUnexecutedEvidenceRespectCurrentPermissionsAndVersion() {
    long snapshot = freezeRunFixture();
    long run = createRun(snapshot);
    runs.next(owner, library, set, snapshot, run, 2);
    runs.cancel(owner, library, set, snapshot, run);
    long nextRun = createRun(snapshot);
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    var hidden = runs.detail(owner, library, set, snapshot, run);
    assertEquals(1, hidden.unavailable());
    assertEquals("CURRENTLY_HIDDEN", hidden.rows().getFirst().outcome());
    assertTrue(hidden.rows().getFirst().hits().isEmpty());
    assertNull(hidden.rows().getFirst().targetCount());
    assertNull(hidden.recallAt10());
    jdbc.update(
        "UPDATE knowledge_document SET restricted=FALSE,version=version+1 WHERE id=?", document);
    runs.next(owner, library, set, snapshot, nextRun, 2);
    assertEquals(
        "EVIDENCE_UNAVAILABLE",
        runs.detail(owner, library, set, snapshot, nextRun).rows().getFirst().outcome());
    assertEquals(0, runs.detail(owner, library, set, snapshot, run).scored());
  }

  @Test
  void evaluationRunHttpRequiresLoginCsrfAndFrozenVersion() throws Exception {
    long snapshot = freezeRunFixture();
    String url = "/api/libraries/" + library + "/evaluation-sets/" + set + "/runs";
    mvc.perform(get(url).param("snapshot", "1")).andExpect(status().isUnauthorized());
    mvc.perform(
            post(url)
                .with(user(owner))
                .session(session())
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(url)
                .with(user(owner))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isBadRequest());
    long run = createRun(snapshot);
    mvc.perform(
            post(url + "/" + run + "/next")
                .with(user(owner))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content("{\"snapshot\":1,\"position\":2}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.nextPosition").value(4));
    mvc.perform(get(url + "/" + run).param("snapshot", "1").with(user(owner)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.rows[0].hits[0].documentId").value(document));
  }

  @Test
  void unlabelledAndEmptyDraftsCannotFreeze() {
    assertEquals(409, failure(() -> sets.freeze(owner, library, set, 0)));
    sets.save(owner, library, set, 1, 0, "尚未标注", UNLABELED, "", List.of());
    assertEquals(409, failure(() -> sets.freeze(owner, library, set, 1)));
    assertTrue(sets.history(owner, library, set, Long.MAX_VALUE).items().isEmpty());
  }

  @Test
  void independentFrozenVersionsRetainQuestionAndEvidence() {
    var reference = ref();
    sets.save(owner, library, set, 1, 0, "费用何时审批", ANSWERABLE, "先审批", List.of(reference));
    assertEquals(1, sets.freeze(owner, library, set, 1).version());
    assertEquals(
        409, failure(() -> sets.save(owner, library, set, 1, 1, "旧版本", NO_ANSWER, "", List.of())));
    sets.save(owner, library, set, 1, 2, "第二个问题", NO_LIBRARY_ACCESS, "", List.of());
    assertEquals(2, sets.freeze(owner, library, set, 3).version());
    assertEquals(
        List.of(2L, 1L),
        sets.history(owner, library, set, Long.MAX_VALUE).items().stream()
            .map(EvaluationSetService.Frozen::version)
            .toList());
    var first = sets.detail(owner, library, set, 1).questions().getFirst();
    assertEquals("费用何时审批", first.question());
    assertEquals(List.of(reference), first.evidence());
    assertEquals(
        NO_LIBRARY_ACCESS, sets.detail(owner, library, set, 2).questions().getFirst().scenario());
    sets.remove(owner, library, set, 1, 4);
    assertTrue(sets.detail(owner, library, set, 0).questions().isEmpty());
    assertEquals(1, sets.detail(owner, library, set, 1).questions().size());
  }

  @Test
  void standardEvidenceBecomesUnavailableWhenDocumentChangesOrIsRestricted() {
    var pinned = ref();
    sets.save(owner, library, set, 1, 0, "内部问题", ANSWERABLE, "不可泄露的答案", List.of(pinned));
    sets.freeze(owner, library, set, 1);
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    var hidden = sets.detail(owner, library, set, 1).questions().getFirst();
    assertFalse(hidden.available());
    assertNull(hidden.question());
    assertNull(hidden.expectedAnswer());
    assertTrue(hidden.evidence().isEmpty());
    assertEquals(409, failure(() -> sets.freeze(owner, library, set, 2)));
    jdbc.update(
        "UPDATE knowledge_document SET restricted=FALSE,version=version+1 WHERE id=?", document);
    assertFalse(sets.detail(owner, library, set, 1).questions().getFirst().available());
    sets.save(owner, library, set, 1, 2, "重新标注", ANSWERABLE, "当前批准内容", List.of(ref()));
    assertTrue(sets.detail(owner, library, set, 0).questions().getFirst().available());
    assertFalse(sets.detail(owner, library, set, 1).questions().getFirst().available());
  }

  @Test
  void scenarioValidationSeparatesConflictAndPermissionCases() {
    assertEquals(
        400,
        failure(
            () -> sets.save(owner, library, set, 1, 0, "矛盾问题", CONFLICT, "说明差异", List.of(ref()))));
    assertEquals(
        400,
        failure(
            () ->
                sets.save(
                    owner, library, set, 1, 0, "白名单问题", DOCUMENT_RESTRICTED, "不能填写答案", List.of())));
    assertEquals(
        400,
        failure(
            () ->
                sets.save(
                    owner, library, set, 1, 0, "重复证据", ANSWERABLE, "结果", List.of(ref(), ref()))));
    sets.save(owner, library, set, 1, 0, "证据受限时应拒答", DOCUMENT_RESTRICTED, "", List.of());
    assertEquals(1, sets.freeze(owner, library, set, 1).version());
  }

  @Test
  void evaluationDataRequiresBothManagementAndReading() {
    assertEquals(404, failure(() -> sets.list(reader, library, Long.MAX_VALUE)));
    assertEquals(404, failure(() -> sets.detail(admin, library, set, 0)));
    assertEquals(404, failure(() -> sets.detail(other, foreign, set, 0)));
    content.member(owner, library, id(admin), "READER");
    assertEquals(set, sets.detail(admin, library, set, 0).set().id());
    content.revoke(owner, library, id(admin));
    assertEquals(404, failure(() -> sets.detail(admin, library, set, 0)));
  }

  @Test
  void gapIsOptInIdempotentAndVisibleOnlyToReporterOrEligibleManager() {
    String request = UUID.randomUUID().toString();
    var first = gaps.submit(reader, library, request, "标题", "正文");
    assertEquals(first.id(), gaps.submit(reader, library, request, "标题", "正文").id());
    assertEquals(409, failure(() -> gaps.submit(reader, library, request, "不同标题", "正文")));
    assertEquals(1, gaps.list(reader, library, false, Long.MAX_VALUE).items().size());
    assertTrue(gaps.list(other, library, false, Long.MAX_VALUE).items().isEmpty());
    assertEquals(404, failure(() -> gaps.list(reader, library, true, Long.MAX_VALUE)));
    assertEquals(404, failure(() -> gaps.list(admin, library, true, Long.MAX_VALUE)));
    assertEquals(1, gaps.list(owner, library, true, Long.MAX_VALUE).items().size());
  }

  @Test
  void processingDecisionHasVersionAndSurvivesReporterRecheck() {
    var gap = submit();
    assertEquals(
        404, failure(() -> gaps.transition(other, library, gap.id(), 0, "WITHDRAWN", null)));
    assertEquals(
        404, failure(() -> gaps.transition(reader, library, gap.id(), 0, "RESOLVED", "越权处理")));
    assertEquals(400, failure(() -> gaps.transition(owner, library, gap.id(), 0, "RESOLVED", "")));
    assertEquals(
        "RESOLVED", gaps.transition(owner, library, gap.id(), 0, "RESOLVED", "已补齐流程").status());
    assertEquals(
        409, failure(() -> gaps.transition(reader, library, gap.id(), 0, "WITHDRAWN", null)));
    assertEquals(
        "已补齐流程", gaps.list(reader, library, false, Long.MAX_VALUE).items().getFirst().decision());
    content.revoke(owner, library, id(reader));
    assertEquals(404, failure(() -> gaps.list(reader, library, false, Long.MAX_VALUE)));
  }

  @Test
  void archivesRemainReadOnlyForBothWorkflows() {
    var gap = submit();
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertEquals(set, sets.detail(owner, library, set, 0).set().id());
    assertEquals(409, failure(() -> sets.create(owner, library, "拒绝新建")));
    assertEquals(409, failure(this::submit));
    assertEquals(
        409, failure(() -> gaps.transition(owner, library, gap.id(), 0, "DISMISSED", "不适用")));
    assertEquals(1, gaps.list(reader, library, false, Long.MAX_VALUE).items().size());
  }

  @Test
  void httpRequiresLoginCsrfAndExplicitVersion() throws Exception {
    String base = "/api/libraries/" + library;
    mvc.perform(get(base + "/evaluation-sets")).andExpect(status().isUnauthorized());
    mvc.perform(get(base + "/evaluation-sets").with(user(reader)).session(session()))
        .andExpect(status().isNotFound());
    mvc.perform(
            post(base + "/evaluation-sets")
                .with(user(owner))
                .session(session())
                .contentType("application/json")
                .content("{\"name\":\"test\"}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(base + "/evaluation-sets/" + set + "/freeze")
                .with(user(owner))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isBadRequest());
    submit();
    mvc.perform(get(base + "/knowledge-gaps?inbox=true").with(user(owner)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].reporterId").doesNotExist());
  }
}
