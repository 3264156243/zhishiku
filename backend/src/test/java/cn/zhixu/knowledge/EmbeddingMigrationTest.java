package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.search.EmbeddingMigrationService;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

/** Migration intent only: no endpoint switches a model, queues a task, or sends source text. */
class EmbeddingMigrationTest extends EmbeddingSnapshotTest {
  @Autowired EmbeddingMigrationService migrations;

  @Test
  void buildCapturesProfileAndRejectsDifferentModelBeforeCallingOrPublishing() {
    long id = published("配置身份校验。");
    var plan = retrieval.prepareBuild(owner, id, null);
    assertEquals(cn.zhixu.knowledge.model.SiliconFlowEmbedding.PROFILE, plan.profile());
    var incompatible =
        new cn.zhixu.knowledge.search.HybridAnswerRetrieval.BuildPlan(
            plan.actor(),
            plan.authVersion(),
            plan.documentId(),
            plan.libraryId(),
            plan.documentVersion(),
            plan.contentRevision(),
            plan.buildId(),
            plan.chunking(),
            new cn.zhixu.knowledge.model.EmbeddingProfile("siliconflow", "example/different", 1024),
            plan.passages());
    clearInvocations(embeddings);
    assertEquals(409, errorStatus(() -> retrieval.executeBatch(incompatible, 0, 1)));
    assertEquals(409, errorStatus(() -> retrieval.publishBuild(incompatible, List.of())));
    verify(embeddings, never()).embed(anyList());
    assertNull(retrieval.documentIndex(owner, id).buildId());
  }

  @Test
  void queryCapturesProfileAndRejectsProviderChangesBeforeSendingQuestion() {
    fake();
    var plan =
        retrieval.prepareQuery(owner, "配置检查", List.of(library), List.of(library), "fulltext", true);
    assertEquals(cn.zhixu.knowledge.model.SiliconFlowEmbedding.PROFILE, plan.profile());
    var incompatible =
        new cn.zhixu.knowledge.search.HybridAnswerRetrieval.QueryPlan(
            plan.actor(),
            plan.question(),
            plan.scopes(),
            plan.declaredScopes(),
            plan.mode(),
            plan.approvedLibraries(),
            new cn.zhixu.knowledge.model.EmbeddingProfile("other", "BAAI/bge-m3", 1024),
            true);
    clearInvocations(embeddings);
    assertFalse(retrieval.currentApproval(incompatible));
    assertEquals(409, errorStatus(() -> retrieval.executeQuery(incompatible)));
    verify(embeddings, never()).embed(anyList());
  }

  @Test
  void invalidStoredVectorIsExcludedInsteadOfEnteringRanking() {
    long id = published("损坏向量检查。");
    retrieval.index(owner, id, null);
    var plan =
        retrieval.prepareQuery(owner, "检查", List.of(library), List.of(library), "fulltext", true);
    var query = retrieval.executeQuery(plan);
    assertFalse(retrieval.matchesForQuery(owner, plan, query).isEmpty());
    jdbc.update(
        "UPDATE document_embedding_chunk SET embedding=? WHERE document_id=?", new byte[4096], id);
    assertTrue(retrieval.matchesForQuery(owner, plan, query).isEmpty());
  }

  private long published(String body) {
    fake();
    return document(library, editor, "迁移预检.txt", body + UUID.randomUUID(), true);
  }

  private EmbeddingMigrationService.Configuration save(long version, String model, int dimensions) {
    return migrations.save(owner, library, version, model, dimensions);
  }

  private int errorStatus(org.junit.jupiter.api.function.Executable action) {
    return assertThrows(ApiException.class, action).status;
  }

  private List<String> codes(EmbeddingMigrationService.Preview report) {
    return report.blockers().stream().map(v -> v.code()).toList();
  }

  @Test
  void defaultIsUnsavedAndSavingDoesNotChangeRuntimeOrTriggerModelRequests() {
    fake();
    var initial = migrations.configuration(owner, library);
    assertEquals(0, initial.target().version());
    assertNull(initial.target().createdAt());
    assertEquals("BAAI/bge-m3", initial.currentModel());
    assertTrue(initial.writable());
    assertEquals(409, errorStatus(() -> migrations.preview(owner, library, 0)));
    clearInvocations(embeddings);
    var first = save(0, "BAAI/bge-m3", 1024);
    assertEquals(1, first.target().version());
    assertEquals(first, save(1, "BAAI/bge-m3", 1024));
    var second = save(1, "example/embedding-next", 768);
    assertEquals(2, second.target().version());
    assertEquals("BAAI/bge-m3", second.currentModel());
    assertEquals(1024, second.currentDimensions());
    assertEquals(owner, second.target().createdBy());
    verify(embeddings, never()).embed(anyList());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_job WHERE library_id=?", Integer.class, library));
  }

  @Test
  void staleEditorsAndAuditFailureCannotAdvanceTargetVersion() {
    fake();
    save(0, "BAAI/bge-m3", 1024);
    assertEquals(409, errorStatus(() -> save(0, "example/stale", 768)));
    doThrow(new IllegalStateException("fixture audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("EMBEDDING_MIGRATION_TARGET_SAVED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> save(1, "example/next", 768));
    assertEquals(1, migrations.configuration(owner, library).target().version());
    assertEquals(1, migrations.history(owner, library, null).items().size());
  }

  @Test
  void historyHasImmutableBoundedCursorPagesAndIsLibraryScoped() {
    fake();
    for (int i = 0; i < 22; i++) save(i, "example/model-" + i, 768);
    var first = migrations.history(owner, library, null);
    assertEquals(20, first.items().size());
    assertEquals(22, first.items().getFirst().version());
    assertNotNull(first.nextBefore());
    save(22, "example/newer", 1024);
    var older = migrations.history(owner, library, first.nextBefore());
    assertEquals(List.of(2L, 1L), older.items().stream().map(v -> v.version()).toList());
    assertNull(older.nextBefore());
    assertEquals("example/model-0", older.items().getLast().model());
    assertEquals(400, errorStatus(() -> migrations.history(owner, library, 0L)));
    long other = content.createLibrary(owner, "迁移其他库", "");
    doReturn(List.of(library, other)).when(embeddings).libraries();
    assertTrue(migrations.history(owner, other, null).items().isEmpty());
  }

  @Test
  void invalidNamesDimensionsAndVersionsAreRejectedByService() {
    fake();
    for (String invalid :
        Arrays.asList(null, "", " ", "example/model\n", "a".repeat(121), "<html>"))
      assertEquals(400, errorStatus(() -> save(0, invalid, 768)));
    for (int invalid : new int[] {127, 4097, 0})
      assertEquals(400, errorStatus(() -> save(0, "example/model", invalid)));
    assertEquals(400, errorStatus(() -> save(-1, "example/model", 768)));
    assertEquals(0, migrations.configuration(owner, library).target().version());
  }

  @Test
  void previewClassifiesKeepBuildAndExcludedWithoutChangingIndexesOrJobs() {
    long indexed = published("已建索引。"),
        missing = published("等待建索引。"),
        draft = document(library, editor, "草稿.txt", "未发布" + UUID.randomUUID(), false);
    retrieval.index(owner, indexed, null);
    var before = retrieval.documentIndex(owner, indexed);
    save(0, "BAAI/bge-m3", 1024);
    clearInvocations(embeddings);
    var report = migrations.preview(owner, library, 1);
    assertTrue(report.checksPassed());
    assertEquals(1, report.keep());
    assertEquals(1, report.build());
    assertEquals(1, report.excluded());
    assertEquals(0, report.rebuild());
    assertEquals(2, report.targetChunks());
    assertEquals(8192L, report.estimatedVectorBytes());
    assertTrue(report.estimateComplete());
    assertEquals(before, retrieval.documentIndex(owner, indexed));
    verify(embeddings, never()).embed(anyList());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_job WHERE library_id=?", Integer.class, library));
    assertEquals(
        "BUILD",
        report.items().stream()
            .filter(v -> v.documentId() == missing)
            .findFirst()
            .orElseThrow()
            .action());
    assertEquals(
        "EXCLUDED",
        report.items().stream()
            .filter(v -> v.documentId() == draft)
            .findFirst()
            .orElseThrow()
            .action());
  }

  @Test
  void differentModelAndLargerDimensionsReportExplicitCompatibilityBlockers() {
    long id = published("模型迁移。");
    retrieval.index(owner, id, null);
    save(0, "example/embedding-next", 1536);
    var report = migrations.preview(owner, library, 1);
    assertFalse(report.checksPassed());
    assertEquals(1, report.rebuild());
    assertTrue(codes(report).containsAll(List.of("TARGET_NOT_CONNECTED", "VECTOR_STORAGE_LIMIT")));
    assertEquals(6144L, report.estimatedVectorBytes());
    assertEquals("BAAI/bge-m3", retrieval.documentIndex(owner, id).publication().model());
  }

  @Test
  void unknownPublicationAndNewChunkPolicyRequireRebuild() {
    long id = published("原策略。");
    retrieval.index(owner, id, null);
    save(0, "BAAI/bge-m3", 1024);
    doReturn(
            new cn.zhixu.knowledge.conversation.CitationLocator.PartitionPolicy(
                "future-policy", 64, 32))
        .when(locator)
        .partitionPolicy();
    assertEquals(1, migrations.preview(owner, library, 1).rebuild());
    jdbc.update("DELETE FROM embedding_index_publication WHERE document_id=?", id);
    assertEquals(1, migrations.preview(owner, library, 1).rebuild());
  }

  @Test
  void pendingJobsAndArchivedLibraryAreReportedWithoutCancellingWork() {
    long id = published("任务。");
    save(0, "BAAI/bge-m3", 1024);
    jobs.enqueue(owner, id, null);
    var report = migrations.preview(owner, library, 1);
    assertTrue(codes(report).contains("ACTIVE_JOBS"));
    assertEquals("QUEUED", jobs.list(owner, library).getFirst().state());
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertFalse(migrations.configuration(owner, library).writable());
    assertTrue(codes(migrations.preview(owner, library, 1)).contains("LIBRARY_READ_ONLY"));
    assertEquals(409, errorStatus(() -> save(1, "example/new", 768)));
  }

  @Test
  void anyUnreadableSourceRejectsTheWholeReportAndRevocationHidesConfiguration() {
    long id = published("受限正文。");
    save(0, "BAAI/bge-m3", 1024);
    governance.access(owner, id, true, List.of(editorId), governance.access(owner, id).version());
    assertEquals(404, errorStatus(() -> migrations.preview(owner, library, 1)));
    assertEquals(403, errorStatus(() -> migrations.configuration(editor, library)));
    doReturn(List.of()).when(embeddings).libraries();
    assertEquals(404, errorStatus(() -> migrations.configuration(owner, library)));
    assertEquals(404, errorStatus(() -> migrations.history(owner, library, null)));
    assertEquals(404, errorStatus(() -> save(1, "example/new", 768)));
  }

  @Test
  void staleTargetsAreRejectedAndFingerprintChangesWithDocumentOrJobState() {
    long id = published("指纹。");
    save(0, "BAAI/bge-m3", 1024);
    var first = migrations.preview(owner, library, 1);
    assertEquals(first.fingerprint(), migrations.preview(owner, library, 1).fingerprint());
    retrieval.index(owner, id, null);
    assertNotEquals(first.fingerprint(), migrations.preview(owner, library, 1).fingerprint());
    var second = migrations.preview(owner, library, 1);
    jobs.enqueue(owner, id, null);
    assertNotEquals(second.fingerprint(), migrations.preview(owner, library, 1).fingerprint());
    save(1, "example/next", 768);
    assertEquals(409, errorStatus(() -> migrations.preview(owner, library, 1)));
  }

  @Test
  void tooManyDocumentsAreBoundedBeforeGeneratingAnIncompleteReport() {
    fake();
    for (int i = 0; i < 201; i++)
      document(library, editor, "预检上限.txt", "草稿" + i + UUID.randomUUID(), false);
    save(0, "BAAI/bge-m3", 1024);
    assertEquals(409, errorStatus(() -> migrations.preview(owner, library, 1)));
  }

  @Test
  void oversizedDocumentMakesEstimateExplicitlyIncomplete() {
    published("# 标题\n正文\n".repeat(513));
    save(0, "BAAI/bge-m3", 1024);
    var report = migrations.preview(owner, library, 1);
    assertEquals(1, report.blocked());
    assertFalse(report.estimateComplete());
    assertNull(report.estimatedVectorBytes());
    assertTrue(codes(report).contains("DOCUMENT_CHUNK_LIMIT"));
  }

  @Test
  void plannedLibraryCapacityIsCheckedWithoutRequestingAnyVectors() {
    for (int i = 0; i < 3; i++) published("# 标题\n正文\n".repeat(350));
    save(0, "BAAI/bge-m3", 1024);
    clearInvocations(embeddings);
    var report = migrations.preview(owner, library, 1);
    assertTrue(codes(report).contains("LIBRARY_CHUNK_LIMIT"));
    assertTrue(report.targetChunks() > 1024);
    verify(embeddings, never()).embed(anyList());
  }

  @Test
  void webEndpointsValidateInputsRequireCsrfAndMinimizeReturnedData() throws Exception {
    published("接口受限信息。");
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, owner));
    String path = "/api/admin/embedding-index/libraries/" + library + "/migration-target";
    mvc.perform(
            put(path)
                .with(user(owner))
                .session(session)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            put(path)
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":0,\"model\":\"example/next\",\"dimensions\":0}"))
        .andExpect(status().isBadRequest());
    save(0, "BAAI/bge-m3", 1024);
    mvc.perform(
            post(path + "/preview")
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":1}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].documentId").exists())
        .andExpect(jsonPath("$.items[0].content").doesNotExist())
        .andExpect(jsonPath("$.items[0].embedding").doesNotExist())
        .andExpect(jsonPath("$.target.apiKey").doesNotExist())
        .andExpect(jsonPath("$.target.baseUrl").doesNotExist());
  }
}
