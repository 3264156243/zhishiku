package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import cn.zhixu.knowledge.search.EmbeddingJobRunner;
import cn.zhixu.knowledge.search.EmbeddingJobService;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Exercises the production batch loop with synthetic vectors and real persisted checkpoints. */
class EmbeddingBatchTest extends EmbeddingJobTest {
  private long longDocument() {
    fake();
    return document(library, editor, "长文分批合成资料.txt", "差旅制度" + "企😀业".repeat(4200), true);
  }

  private List<float[]> vectors(List<String> texts, int axis) {
    return texts.stream()
        .map(
            text -> {
              var vector = new float[SiliconFlowEmbedding.DIMENSIONS];
              vector[axis] = 1;
              return vector;
            })
        .toList();
  }

  private EmbeddingJobRunner worker() {
    return new EmbeddingJobRunner(jobs, retrieval);
  }

  private EmbeddingJobService.Job state() {
    return jobs.list(owner, library).getFirst();
  }

  private int stages(long target) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM embedding_job_stage WHERE document_id=?", Integer.class, target);
  }

  private void due(long target) {
    jdbc.update(
        "UPDATE embedding_job SET next_attempt_at='2000-01-01 00:00:00' WHERE document_id=?",
        target);
  }

  @Test
  void longDocumentUsesBoundedRequestsAndOnlyPublishesTheWholeBuild() {
    long target = longDocument();
    var plan = retrieval.prepareBuild(owner, target, null);
    assertTrue(plan.passages().size() > 32);
    var calls = new ArrayList<Integer>();
    doAnswer(
            call -> {
              List<String> texts = call.getArgument(0);
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              assertTrue(texts.size() <= 32);
              for (String text : texts) {
                assertTrue(text.codePointCount(0, text.length()) <= 256);
                assertFalse(Character.isLowSurrogate(text.charAt(0)));
                assertFalse(Character.isHighSurrogate(text.charAt(text.length() - 1)));
              }
              assertEquals("MISSING", retrieval.documentIndex(owner, target).state());
              calls.add(texts.size());
              return vectors(texts, 0);
            })
        .when(embeddings)
        .embed(anyList());
    jobs.enqueue(owner, target, null);
    worker().process();
    assertEquals("SUCCEEDED", state().state());
    assertEquals(plan.passages().size(), state().completedChunks());
    assertEquals(plan.passages().size(), state().totalChunks());
    assertEquals((plan.passages().size() + 31) / 32, calls.size());
    assertEquals("READY", retrieval.documentIndex(owner, target).state());
    assertEquals(0, stages(target));
    var body = content.read(owner, target).content();
    var rebuilt = new StringBuilder();
    for (var passage : plan.passages()) {
      assertEquals(
          body.substring(passage.location().start(), passage.location().end()), passage.quote());
      assertEquals(
          content.read(owner, target).contentRevision(), passage.location().contentRevision());
      rebuilt.append(passage.quote());
    }
    assertEquals(body, rebuilt.toString());
  }

  @Test
  void failedSecondBatchKeepsOldIndexAndResumesOnlyUnfinishedBatches() {
    long target = longDocument();
    retrieval.index(owner, target, null);
    var old = retrieval.documentIndex(owner, target);
    int total = old.indexedChunks();
    var count = new AtomicInteger();
    doAnswer(
            call -> {
              assertEquals(old, retrieval.documentIndex(owner, target));
              if (count.incrementAndGet() == 2) throw new SiliconFlowEmbedding.Unavailable();
              return vectors(call.getArgument(0), 1);
            })
        .when(embeddings)
        .embed(anyList());
    var queued = jobs.enqueue(owner, target, null);
    worker().process();
    assertEquals("RETRY_WAIT", state().state());
    assertEquals(32, state().completedChunks());
    assertEquals(32, stages(target));
    assertEquals(old, retrieval.documentIndex(owner, target));
    due(target);
    worker().process();
    assertEquals("SUCCEEDED", state().state());
    assertEquals(queued.runId(), state().runId());
    assertEquals(2, state().attempts());
    assertEquals((total + 31) / 32 + 1, count.get());
    assertNotEquals(old.buildId(), retrieval.documentIndex(owner, target).buildId());
    assertEquals(0, stages(target));
  }

  @Test
  void cancelWhileSecondRequestRunsDiscardsStagedAndReturnedVectors() {
    long target = longDocument();
    var count = new AtomicInteger();
    doAnswer(
            call -> {
              if (count.incrementAndGet() == 2) {
                assertEquals(32, stages(target));
                jobs.change(owner, target, state().version(), false);
              }
              return vectors(call.getArgument(0), 0);
            })
        .when(embeddings)
        .embed(anyList());
    jobs.enqueue(owner, target, null);
    worker().process();
    assertEquals(2, count.get());
    assertEquals("CANCELLED", state().state());
    assertEquals(0, stages(target));
    assertEquals("MISSING", retrieval.documentIndex(owner, target).state());
  }

  @Test
  void revokeBeforeNextBatchSendsNoFurtherTextAndDiscardsCheckpoint() {
    long target = longDocument();
    jobs.enqueue(owner, target, null);
    var lease = jobs.claim();
    assertTrue(jobs.stage(lease, 0, retrieval.executeBatch(lease.plan(), 0, 32)));
    governance.access(
        owner, target, true, List.of(editorId), governance.access(owner, target).version());
    clearInvocations(embeddings);
    assertThrows(ApiException.class, () -> jobs.progress(lease));
    jobs.fail(lease, false);
    verify(embeddings, never()).embed(anyList());
    assertEquals(0, stages(target));
    assertEquals(
        "BLOCKED",
        jdbc.queryForObject(
            "SELECT state FROM embedding_job WHERE document_id=?", String.class, target));
  }

  @Test
  void leaseTakeoverResumesCheckpointAndFencesTheOldWorker() {
    long target = longDocument();
    jobs.enqueue(owner, target, null);
    var old = jobs.claim();
    assertTrue(jobs.stage(old, 0, retrieval.executeBatch(old.plan(), 0, 32)));
    jdbc.update(
        "UPDATE embedding_job SET lease_until='2000-01-01 00:00:00' WHERE document_id=?", target);
    var replacement = jobs.claim();
    assertEquals(old.runId(), replacement.runId());
    assertNotEquals(old.token(), replacement.token());
    assertEquals(32, jobs.progress(replacement));
    assertEquals(-1, jobs.progress(old));
    int tail = replacement.plan().passages().size() - 32;
    assertTrue(tail <= 32);
    assertFalse(jobs.stage(old, 32, retrieval.executeBatch(old.plan(), 32, tail)));
    assertTrue(jobs.stage(replacement, 32, retrieval.executeBatch(replacement.plan(), 32, tail)));
    assertTrue(jobs.publishStaged(replacement));
    assertEquals("SUCCEEDED", state().state());
  }

  @Test
  void changedSnapshotClearsPriorCheckpointBeforeResume() {
    long target = longDocument();
    jobs.enqueue(owner, target, null);
    var old = jobs.claim();
    jobs.stage(old, 0, retrieval.executeBatch(old.plan(), 0, 32));
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", target);
    jdbc.update(
        "UPDATE embedding_job SET lease_until='2000-01-01 00:00:00' WHERE document_id=?", target);
    var fresh = jobs.claim();
    assertEquals(old.runId(), fresh.runId());
    assertEquals(0, jobs.progress(fresh));
    assertEquals(0, stages(target));
    assertEquals(-1, jobs.progress(old));
  }

  @Test
  void completeCheckpointRetriesAuditWithoutCallingTheModelAgain() {
    long target = longDocument();
    retrieval.index(owner, target, null);
    var old = retrieval.documentIndex(owner, target);
    jobs.enqueue(owner, target, null);
    doThrow(new IllegalStateException("synthetic audit outage"))
        .when(audit)
        .record(eq(owner), eq("DOCUMENT_EMBEDDING_INDEXED"), eq("DOCUMENT"), eq(target));
    worker().process();
    assertEquals("RETRY_WAIT", state().state());
    assertEquals(state().totalChunks(), stages(target));
    assertEquals(old, retrieval.documentIndex(owner, target));
    doCallRealMethod()
        .when(audit)
        .record(eq(owner), eq("DOCUMENT_EMBEDDING_INDEXED"), eq("DOCUMENT"), eq(target));
    clearInvocations(embeddings);
    due(target);
    worker().process();
    verify(embeddings, never()).embed(anyList());
    assertEquals("SUCCEEDED", state().state());
    assertEquals(0, stages(target));
  }

  @Test
  void policyDisableClearsAutomaticCheckpointsAndPreventsNextRequest() {
    jobs.policy(owner, library, true, 0);
    long target = longDocument();
    var lease = jobs.claim();
    jobs.stage(lease, 0, retrieval.executeBatch(lease.plan(), 0, 32));
    jobs.policy(owner, library, false, 1);
    assertEquals("CANCELLED", state().state());
    assertEquals(0, stages(target));
    assertEquals(-1, jobs.progress(lease));
  }

  @Test
  void archiveRetainsCheckpointAndResumesAfterRestoration() {
    long target = longDocument();
    jobs.enqueue(owner, target, null);
    var old = jobs.claim();
    jobs.stage(old, 0, retrieval.executeBatch(old.plan(), 0, 32));
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertThrows(ApiException.class, () -> jobs.progress(old));
    jobs.fail(old, false);
    assertEquals("PAUSED", state().state());
    assertEquals(32, stages(target));
    jdbc.update("UPDATE knowledge_library SET state='ACTIVE' WHERE id=?", library);
    due(target);
    var resumed = jobs.claim();
    assertEquals(32, jobs.progress(resumed));
    assertFalse(jobs.publishStaged(old));
  }

  @Test
  void partialOrInvalidBatchCannotAdvanceProgressOrBePublished() {
    long target = longDocument();
    jobs.enqueue(owner, target, null);
    var lease = jobs.claim();
    var batch = retrieval.executeBatch(lease.plan(), 0, 32);
    assertThrows(ApiException.class, () -> jobs.stage(lease, 0, batch.subList(0, 31)));
    assertEquals(0, stages(target));
    assertEquals(0, state().completedChunks());
    assertTrue(jobs.stage(lease, 0, batch));
    assertThrows(ApiException.class, () -> jobs.stage(lease, 0, batch));
    assertThrows(ApiException.class, () -> jobs.publishStaged(lease));
    assertEquals("MISSING", retrieval.documentIndex(owner, target).state());
  }

  @Test
  void documentCeilingRejectsOversizeBeforeAnyExternalRequest() {
    long target = document(library, editor, "超限.txt", "长".repeat(240 * 513), true);
    clearInvocations(embeddings);
    var error = assertThrows(ApiException.class, () -> jobs.enqueue(owner, target, null));
    assertEquals(409, error.status);
    assertTrue(error.getMessage().contains("512"));
    verify(embeddings, never()).embed(anyList());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_job WHERE document_id=?", Integer.class, target));
  }

  @Test
  void queriesDuringPublicationSeeOneWholeGenerationIncludingVectorMetadata() throws Exception {
    long target = longDocument();
    doAnswer(call -> vectors(call.getArgument(0), 0)).when(embeddings).embed(anyList());
    retrieval.index(owner, target, null);
    var old = retrieval.documentIndex(owner, target);
    jobs.enqueue(owner, target, null);
    var lease = jobs.claim();
    for (int offset = 0; offset < lease.plan().passages().size(); offset += 32) {
      int count = Math.min(32, lease.plan().passages().size() - offset);
      var quotes =
          lease.plan().passages().subList(offset, offset + count).stream()
              .map(c -> c.quote())
              .toList();
      jobs.stage(lease, offset, vectors(quotes, 1));
    }
    var inserted = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    doAnswer(
            call -> {
              call.callRealMethod();
              inserted.countDown();
              assertTrue(release.await(10, java.util.concurrent.TimeUnit.SECONDS));
              return null;
            })
        .when(audit)
        .record(eq(owner), eq("DOCUMENT_EMBEDDING_INDEXED"), eq("DOCUMENT"), eq(target));
    var observed = new java.util.HashSet<String>();
    try (var workers = java.util.concurrent.Executors.newSingleThreadExecutor()) {
      var write = workers.submit(() -> jobs.publishStaged(lease));
      try {
        assertTrue(inserted.await(5, java.util.concurrent.TimeUnit.SECONDS));
        observed.add(assertWholeGeneration(target, old.indexedChunks(), old.contentRevision()));
        assertTrue(observed.contains(old.buildId()));
        release.countDown();
        for (int i = 0; i < 20; i++)
          observed.add(assertWholeGeneration(target, old.indexedChunks(), old.contentRevision()));
        assertTrue(write.get(5, java.util.concurrent.TimeUnit.SECONDS));
        String latest = assertWholeGeneration(target, old.indexedChunks(), old.contentRevision());
        assertNotEquals(old.buildId(), latest);
        observed.add(latest);
        assertEquals(java.util.Set.of(old.buildId(), latest), observed);
      } finally {
        release.countDown();
      }
    }
  }

  private String assertWholeGeneration(long target, int count, long revision) {
    var rows =
        jdbc.queryForList(
            "SELECT chunk_number,build_id,content_revision,embedding FROM document_embedding_chunk"
                + " WHERE document_id=? ORDER BY chunk_number",
            target);
    assertEquals(count, rows.size());
    String build = (String) rows.getFirst().get("build_id");
    Float axis = null;
    for (int i = 0; i < rows.size(); i++) {
      var row = rows.get(i);
      assertEquals(i, ((Number) row.get("chunk_number")).intValue());
      assertEquals(build, row.get("build_id"));
      assertEquals(revision, ((Number) row.get("content_revision")).longValue());
      var bytes = (byte[]) row.get("embedding");
      assertEquals(4096, bytes.length);
      float component = java.nio.ByteBuffer.wrap(bytes).getFloat();
      if (axis == null) axis = component;
      else assertEquals(axis.floatValue(), component);
    }
    return build;
  }

  @Test
  void legacySynchronousBuildAlsoSplitsRequestsWithoutHoldingTransactions() {
    long target = longDocument();
    var sizes = new ArrayList<Integer>();
    doAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              List<String> texts = call.getArgument(0);
              sizes.add(texts.size());
              return vectors(texts, 0);
            })
        .when(embeddings)
        .embed(anyList());
    int count = retrieval.index(owner, target, null).indexedChunks();
    assertEquals((count + 31) / 32, sizes.size());
    assertTrue(sizes.stream().allMatch(size -> size <= 32));
    assertEquals("READY", retrieval.documentIndex(owner, target).state());
  }
}
