package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.model.*;
import cn.zhixu.knowledge.search.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;

class EmbeddingLibrarySwitchTest extends EmbeddingCandidateSwitchTest {
  @Autowired EmbeddingLibrarySwitch librarySwitch;
  @Autowired EmbeddingBatchHistory batchHistory;
  private final List<Long> documents = new ArrayList<>();
  private final List<String> candidates = new ArrayList<>();

  private void fixture(boolean first, boolean second) {
    fake();
    documents.clear();
    candidates.clear();
    migrations.save(owner, library, 0, SiliconFlowEmbedding.MODEL, 1024);
    for (int i = 0; i < 2; i++) {
      long id = document(library, editor, "整库资料" + i + ".txt", "整库候选内容。".repeat(45 + i), true);
      documents.add(id);
      retrieval.index(owner, id, null);
    }
    for (int i = 0; i < 2; i++)
      if (i == 0 ? first : second) candidates.add(build(documents.get(i)));
  }

  private String build(long id) {
    var job = targetJobs.submit(owner, id, sources.metadata(id).version(), 1);
    new EmbeddingTargetRunner(targetJobs, embeddings).process();
    assertEquals(
        "SUCCEEDED",
        targetJobs.list(owner, id).stream()
            .filter(j -> j.generationId().equals(job.generationId()))
            .findFirst()
            .orElseThrow()
            .state());
    return job.generationId();
  }

  private Map<Long, String> active() {
    var result = new LinkedHashMap<Long, String>();
    jdbc.query(
        "SELECT d.id,MIN(e.build_id) AS build FROM knowledge_document d JOIN"
            + " document_embedding_chunk e ON e.document_id=d.id WHERE d.library_id=? GROUP BY d.id"
            + " ORDER BY d.id",
        r -> {
          result.put(r.getLong(1), r.getString(2));
        },
        library);
    return result;
  }

  private int reject(org.junit.jupiter.api.function.Executable task) {
    return assertThrows(ApiException.class, task).status;
  }

  @Test
  void batchHistoryKeepsTotalsAndUsesSurvivingJobsForProgress() {
    fixture(false, false);
    var checked = librarySwitch.buildPreview(owner, library, 1);
    var queued = librarySwitch.submitBuild(owner, library, 1, checked.token());
    var first = batchHistory.list(owner, library, null).items().getFirst();
    assertEquals(queued.batchId(), first.id());
    assertEquals(2, first.pending());
    assertNull(first.retryToken());
    var runner = new EmbeddingTargetRunner(targetJobs, embeddings);
    runner.process();
    runner.process();
    var finished = batchHistory.list(owner, library, null).items().getFirst();
    assertEquals(2, finished.ready());
    assertEquals(finished.chunks(), finished.completedChunks());
    var old = queued.jobs().getFirst();
    var live = targetJobs.list(owner, old.documentId()).getFirst();
    targetJobs.delete(owner, old.documentId(), old.generationId(), live.generationVersion());
    var remaining = batchHistory.list(owner, library, null).items().getFirst();
    assertEquals(2, remaining.documents());
    assertEquals(1, remaining.ready());
    assertEquals(1, remaining.removed());
    assertTrue(batchHistory.list(owner, library, remaining.id()).items().isEmpty());
  }

  @Test
  void batchRetriesAllFailedJobsAtomicallyAndFencesRepeat() {
    fixture(false, false);
    var checked = librarySwitch.buildPreview(owner, library, 1);
    var queued = librarySwitch.submitBuild(owner, library, 1, checked.token());
    jdbc.update(
        "UPDATE embedding_target_job SET state='FAILED',version=version+1 WHERE batch_id=?",
        queued.batchId());
    var failed = batchHistory.list(owner, library, null).items().getFirst();
    assertEquals(2, failed.failed());
    assertNotNull(failed.retryToken());
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("EMBEDDING_TARGET_RETRIED"), anyString(), eq(documents.getLast()));
    assertThrows(
        IllegalStateException.class,
        () -> batchHistory.retry(owner, library, failed.id(), failed.retryToken()));
    reset(audit);
    assertEquals(failed, batchHistory.list(owner, library, null).items().getFirst());
    assertEquals(2, batchHistory.retry(owner, library, failed.id(), failed.retryToken()).jobs());
    assertEquals(2, batchHistory.list(owner, library, null).items().getFirst().pending());
    assertEquals(
        409, reject(() -> batchHistory.retry(owner, library, failed.id(), failed.retryToken())));
  }

  @Test
  void batchStatusAndRetryRequireReadAccessToEveryLinkedSource() {
    fixture(false, false);
    var checked = librarySwitch.buildPreview(owner, library, 1);
    var queued = librarySwitch.submitBuild(owner, library, 1, checked.token());
    jdbc.update(
        "UPDATE embedding_target_job SET state='FAILED',version=version+1 WHERE batch_id=?",
        queued.batchId());
    var failed = batchHistory.list(owner, library, null).items().getFirst();
    long document = documents.getLast();
    governance.access(
        owner, document, true, List.of(editorId), governance.access(owner, document).version());
    assertEquals(404, reject(() -> batchHistory.list(owner, library, null)));
    assertEquals(
        404, reject(() -> batchHistory.retry(owner, library, failed.id(), failed.retryToken())));
    assertEquals(
        2,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_job WHERE batch_id=? AND state='FAILED'",
            Integer.class,
            failed.id()));
  }

  @Test
  void batchQueuesOnlyMissingCandidateAndWorkerLeavesCurrentIndexesIntact() {
    fixture(true, false);
    var before = active();
    clearInvocations(embeddings);
    var preview = librarySwitch.buildPreview(owner, library, 1);
    assertTrue(preview.canSubmit());
    assertEquals(1, preview.documents());
    assertTrue(targetJobs.list(owner, documents.get(1)).isEmpty());
    var result = librarySwitch.submitBuild(owner, library, 1, preview.token());
    assertEquals(1, result.documents());
    assertEquals("QUEUED", result.jobs().getFirst().state());
    assertEquals(documents.get(1).longValue(), result.jobs().getFirst().documentId());
    assertEquals(
        candidates.getFirst(),
        targetJobs.list(owner, documents.getFirst()).getFirst().generationId());
    assertEquals(409, reject(() -> librarySwitch.submitBuild(owner, library, 1, preview.token())));
    assertEquals(before, active());
    verify(embeddings, never()).embed(anyList());
    new EmbeddingTargetRunner(targetJobs, embeddings).process();
    assertTrue(librarySwitch.preview(owner, library, 1).canApply());
    assertEquals(before, active());
  }

  @Test
  void failedSecondQueueAuditRollsBackBothCandidateReservationsAndJobs() {
    fixture(false, false);
    var preview = librarySwitch.buildPreview(owner, library, 1);
    assertTrue(preview.canSubmit());
    assertEquals(2, preview.documents());
    doThrow(new IllegalStateException("second queue audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("EMBEDDING_TARGET_QUEUED"), anyString(), eq(documents.get(1)));
    assertThrows(
        IllegalStateException.class,
        () -> librarySwitch.submitBuild(owner, library, 1, preview.token()));
    reset(audit);
    for (long document : documents) assertTrue(targetJobs.list(owner, document).isEmpty());
    assertEquals(preview, librarySwitch.buildPreview(owner, library, 1));
  }

  @Test
  void changedInventoryOrRevokedAccessInvalidatesBatchBeforeEnqueue() {
    fixture(false, false);
    var preview = librarySwitch.buildPreview(owner, library, 1);
    long draft = document(library, editor, "新建草稿.txt", "仅用于核对库清单", false);
    assertEquals(409, reject(() -> librarySwitch.submitBuild(owner, library, 1, preview.token())));
    var rechecked = librarySwitch.buildPreview(owner, library, 1);
    governance.access(
        owner, draft, true, List.of(editorId), governance.access(owner, draft).version());
    assertEquals(
        404, reject(() -> librarySwitch.submitBuild(owner, library, 1, rechecked.token())));
    for (long document : documents) assertTrue(targetJobs.list(owner, document).isEmpty());
  }

  @Test
  void existingReservationsBlockWholeQueueBeforeAnyNewJob() {
    fixture(false, false);
    long document = documents.getFirst();
    for (int index = 0; index < 2; index++) {
      var job = targetJobs.submit(owner, document, sources.metadata(document).version(), 1);
      targetJobs.change(owner, document, job.generationId(), job.version(), false);
    }
    var preview = librarySwitch.buildPreview(owner, library, 1);
    assertFalse(preview.canSubmit());
    assertTrue(preview.blockers().stream().anyMatch(message -> message.contains("已有2份候选")));
    assertEquals(409, reject(() -> librarySwitch.submitBuild(owner, library, 1, preview.token())));
    assertTrue(targetJobs.list(owner, documents.get(1)).isEmpty());
  }

  @Test
  void readOnlyCoverageAndSingleConfirmationReplaceAllCandidatesWithoutModelCalls() {
    fixture(true, true);
    var before = active();
    clearInvocations(embeddings);
    var p = librarySwitch.preview(owner, library, 1);
    assertTrue(p.canApply());
    assertEquals(2, p.ready());
    assertEquals(before, active());
    var result = librarySwitch.apply(owner, library, 1, p.token());
    assertEquals(2, result.documents());
    for (long id : documents) assertNotEquals(before.get(id), active().get(id));
    verify(embeddings, never()).embed(anyList());
    assertEquals(
        2,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_generation WHERE library_id=? AND"
                + " applied_build_id IS NOT NULL",
            Integer.class,
            library));
    assertEquals(409, reject(() -> librarySwitch.apply(owner, library, 1, p.token())));
  }

  @Test
  void missingCandidateBlocksWholeLibraryWithoutPartialPublish() {
    fixture(true, false);
    var before = active();
    var p = librarySwitch.preview(owner, library, 1);
    assertFalse(p.canApply());
    assertEquals(1, p.ready());
    assertTrue(p.items().stream().anyMatch(i -> i.action().equals("MISSING")));
    assertEquals(409, reject(() -> librarySwitch.apply(owner, library, 1, p.token())));
    assertEquals(before, active());
  }

  @Test
  void multipleCandidatesRequireExplicitCleanupRatherThanAutomaticSelection() {
    fixture(true, true);
    build(documents.getFirst());
    var p = librarySwitch.preview(owner, library, 1);
    assertFalse(p.canApply());
    assertTrue(p.items().stream().anyMatch(i -> i.action().equals("AMBIGUOUS")));
  }

  @Test
  void anyUnreadableSourceRejectsEntireCoverageIncludingDrafts() {
    fixture(true, true);
    long hidden = document(library, editor, "私有草稿.txt", "受限草稿", false);
    governance.access(
        owner, hidden, true, List.of(editorId), governance.access(owner, hidden).version());
    assertEquals(404, reject(() -> librarySwitch.preview(owner, library, 1)));
    assertEquals(403, reject(() -> librarySwitch.preview(editor, library, 1)));
  }

  @Test
  void corruptSecondCandidatePreventsFirstCandidateFromPublishing() {
    fixture(true, true);
    var before = active();
    var p = librarySwitch.preview(owner, library, 1);
    jdbc.update(
        "UPDATE embedding_target_chunk SET embedding=? WHERE generation_id=? AND chunk_number=0",
        new byte[4096],
        candidates.get(1));
    assertEquals(409, reject(() -> librarySwitch.apply(owner, library, 1, p.token())));
    assertEquals(before, active());
  }

  @Test
  void wrongTokenAndAddedSourceInvalidateFullInventory() {
    fixture(true, true);
    var p = librarySwitch.preview(owner, library, 1);
    var before = active();
    assertEquals(409, reject(() -> librarySwitch.apply(owner, library, 1, "0".repeat(64))));
    document(library, editor, "新增草稿.txt", "新增资料", false);
    assertEquals(409, reject(() -> librarySwitch.apply(owner, library, 1, p.token())));
    assertEquals(before, active());
  }

  @Test
  void sourceVersionChangeAfterCoverageRejectsAllCandidates() {
    fixture(true, true);
    var p = librarySwitch.preview(owner, library, 1);
    var before = active();
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", documents.get(1));
    assertEquals(409, reject(() -> librarySwitch.apply(owner, library, 1, p.token())));
    assertEquals(before, active());
  }

  @Test
  void auditFailureAfterFirstDocumentRollsBackEveryVectorAndAppliedMarker() {
    fixture(true, true);
    var p = librarySwitch.preview(owner, library, 1);
    var before = active();
    int publications =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_index_publication p JOIN knowledge_document d ON"
                + " d.id=p.document_id WHERE d.library_id=?",
            Integer.class,
            library);
    doThrow(new IllegalStateException("second candidate audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("EMBEDDING_CANDIDATE_APPLIED"), anyString(), eq(documents.get(1)));
    assertThrows(
        IllegalStateException.class, () -> librarySwitch.apply(owner, library, 1, p.token()));
    reset(audit);
    assertEquals(before, active());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_generation WHERE library_id=? AND"
                + " applied_build_id IS NOT NULL",
            Integer.class,
            library));
    assertEquals(
        publications,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_index_publication p JOIN knowledge_document d ON"
                + " d.id=p.document_id WHERE d.library_id=?",
            Integer.class,
            library));
  }

  @Test
  void concurrentSqlReaderSeesCompleteOldLibraryUntilTransactionCommits() throws Exception {
    fixture(true, true);
    var p = librarySwitch.preview(owner, library, 1);
    var before = active();
    var first = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var pool = Executors.newSingleThreadExecutor();
    doAnswer(
            call -> {
              first.countDown();
              assertTrue(release.await(10, TimeUnit.SECONDS));
              return null;
            })
        .when(audit)
        .record(
            eq(owner), eq("EMBEDDING_CANDIDATE_APPLIED"), anyString(), eq(documents.getFirst()));
    try {
      var work = pool.submit(() -> librarySwitch.apply(owner, library, 1, p.token()));
      assertTrue(first.await(10, TimeUnit.SECONDS));
      assertEquals(before, active());
      release.countDown();
      assertEquals(2, work.get(10, TimeUnit.SECONDS).documents());
      for (long id : documents) assertNotEquals(before.get(id), active().get(id));
    } finally {
      release.countDown();
      pool.shutdownNow();
      reset(audit);
    }
  }

  @Test
  void excludedSourcesRetainTheirCurrentIndexAndAreClearlyCounted() {
    fixture(true, false);
    var before = active();
    jdbc.update("UPDATE knowledge_document SET status='DRAFT' WHERE id=?", documents.get(1));
    var p = librarySwitch.preview(owner, library, 1);
    assertTrue(p.canApply());
    assertEquals(1, p.excluded());
    assertEquals(1, p.eligible());
    assertEquals(1, librarySwitch.apply(owner, library, 1, p.token()).documents());
    assertEquals(before.get(documents.get(1)), active().get(documents.get(1)));
  }

  @Test
  void activeJobsAndChangedTargetOrArchiveBlockWholeSwitch() {
    fixture(true, true);
    var p = librarySwitch.preview(owner, library, 1);
    var normal = jobs.enqueue(owner, documents.getFirst(), null);
    assertFalse(librarySwitch.preview(owner, library, 1).canApply());
    assertEquals(409, reject(() -> librarySwitch.apply(owner, library, 1, p.token())));
    jobs.change(owner, documents.getFirst(), normal.version(), false);
    migrations.save(owner, library, 1, "example/other", 1536);
    assertEquals(409, reject(() -> librarySwitch.preview(owner, library, 1)));
    assertFalse(librarySwitch.preview(owner, library, 2).canApply());
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertFalse(librarySwitch.preview(owner, library, 2).canApply());
  }

  @Test
  void inventoryLimitIsCheckedWithoutReturningPartialList() {
    fixture(false, false);
    for (int i = 0; i < 199; i++)
      document(library, editor, "上限草稿" + i + ".txt", "上限草稿" + UUID.randomUUID(), false);
    assertEquals(409, reject(() -> librarySwitch.preview(owner, library, 1)));
  }

  @Test
  void httpCoverageRequiresCsrfAndDoesNotExposeSourceOrCandidateVectors() throws Exception {
    fixture(true, true);
    var session = new MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, owner));
    String prefix = "/api/admin/embedding-index/libraries/" + library + "/candidate-switch";
    mvc.perform(
            post(prefix + "/preview")
                .with(user(owner))
                .session(session)
                .contentType("application/json")
                .content("{\"targetVersion\":1}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(prefix + "/preview")
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content("{\"targetVersion\":1}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.eligible").value(2))
        .andExpect(jsonPath("$.canApply").value(true))
        .andExpect(jsonPath("$.items[0].content").doesNotExist())
        .andExpect(jsonPath("$.items[0].embedding").doesNotExist());
    mvc.perform(
            post(prefix + "/apply")
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post(prefix + "/build-preview")
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content("{\"targetVersion\":1}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.documents").value(0))
        .andExpect(jsonPath("$.canSubmit").value(false));
    mvc.perform(
            post(prefix + "/build")
                .with(user(owner))
                .session(session)
                .contentType("application/json")
                .content("{\"targetVersion\":1,\"token\":\"" + "0".repeat(64) + "\"}"))
        .andExpect(status().isForbidden());
  }
}
