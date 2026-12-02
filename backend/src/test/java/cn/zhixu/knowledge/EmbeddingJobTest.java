package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import cn.zhixu.knowledge.search.EmbeddingJobService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Inherits the existing hybrid compatibility suite; synthetic embeddings, never a quality test. */
class EmbeddingJobTest extends HybridAnswerRetrievalTest {
  @Autowired EmbeddingJobService jobs;
  @MockitoSpyBean AuditService audit;

  @BeforeEach
  void isolateOutstandingWork() {
    jdbc.update(
        "UPDATE embedding_job SET"
            + " state='CANCELLED',lease_token=NULL,lease_until=NULL,version=version+1 WHERE state"
            + " IN ('QUEUED','RUNNING','RETRY_WAIT','PAUSED')");
  }

  private EmbeddingJobService.Lease claimRequired() {
    var lease = jobs.claim();
    assertNotNull(
        lease,
        () ->
            jdbc.queryForList(
                        "SELECT document_id,state,next_attempt_at,lease_until,CURRENT_TIMESTAMP(6)"
                            + " AS db_now FROM embedding_job")
                    .toString()
                + " java="
                + java.time.Instant.now());
    return lease;
  }

  private long published() {
    fake();
    return document(
        library, editor, "索引任务合成资料.txt", "虚构制度：差旅住宿按城市标准报销。" + java.util.UUID.randomUUID(), true);
  }

  private void due(long document) {
    jdbc.update(
        "UPDATE embedding_job SET next_attempt_at='2000-01-01 00:00:00' WHERE document_id=?",
        document);
  }

  @Test
  void persistentQueueDeduplicatesAndPublishesInOneCommit() {
    long target = published();
    var queued = jobs.enqueue(owner, target, change(retrieval.documentIndex(owner, target)));
    assertEquals("QUEUED", queued.state());
    assertEquals(queued.runId(), jobs.enqueue(owner, target, null).runId());
    var lease = claimRequired();
    assertNotNull(lease);
    assertNull(jobs.claim());
    assertEquals("RUNNING", jobs.list(owner, library).getFirst().state());
    var vectors = retrieval.executeBuild(lease.plan());
    assertTrue(jobs.succeed(lease, vectors));
    assertFalse(jobs.succeed(lease, vectors));
    assertEquals("SUCCEEDED", jobs.list(owner, library).getFirst().state());
    assertEquals("READY", retrieval.documentIndex(owner, target).state());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(DISTINCT build_id) FROM document_embedding_chunk WHERE document_id=?",
            Integer.class,
            target));
  }

  @Test
  void cancellationFencesLateCompletionAndOldUiCommands() {
    long target = published();
    jobs.enqueue(owner, target, null);
    var lease = claimRequired();
    var running = jobs.list(owner, library).getFirst();
    var cancelled = jobs.change(owner, target, running.version(), false);
    assertEquals("CANCELLED", cancelled.state());
    assertFalse(jobs.succeed(lease, retrieval.executeBuild(lease.plan())));
    assertEquals("MISSING", retrieval.documentIndex(owner, target).state());
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> jobs.change(owner, target, running.version(), true))
            .status);
    var retried = jobs.change(owner, target, cancelled.version(), true);
    assertNotEquals(cancelled.runId(), retried.runId());
    assertFalse(jobs.succeed(lease, retrieval.executeBuild(lease.plan())));
    var next = claimRequired();
    assertTrue(jobs.succeed(next, retrieval.executeBuild(next.plan())));
  }

  @Test
  void modelFailureRetainsOldIndexAndUsesBoundedBackoffThenManualRecovery() {
    long target = published();
    retrieval.index(owner, target, null);
    String build = retrieval.documentIndex(owner, target).buildId();
    String run = jobs.enqueue(owner, target, null).runId();
    for (int attempt = 1; attempt <= 4; attempt++) {
      var lease = claimRequired();
      assertNotNull(lease);
      jobs.fail(lease, true);
      var job = jobs.list(owner, library).getFirst();
      assertEquals(attempt, job.attempts());
      assertEquals(run, job.runId());
      assertEquals(attempt == 4 ? "FAILED" : "RETRY_WAIT", job.state());
      assertEquals(build, retrieval.documentIndex(owner, target).buildId());
      if (attempt < 4) {
        assertNull(jobs.claim());
        due(target);
      }
    }
    var failure = jobs.list(owner, library).getFirst();
    jobs.change(owner, target, failure.version(), true);
    var lease = claimRequired();
    assertNotNull(
        lease,
        () ->
            jdbc.queryForList(
                        "SELECT document_id,state,next_attempt_at,CURRENT_TIMESTAMP(6) AS db_now"
                            + " FROM embedding_job")
                    .toString()
                + " java="
                + java.time.Instant.now());
    assertTrue(jobs.succeed(lease, retrieval.executeBuild(lease.plan())));
    assertNotEquals(build, retrieval.documentIndex(owner, target).buildId());
  }

  @Test
  void expiredLeaseIsReclaimedAndPriorWorkerCannotPublish() {
    long target = published();
    jobs.enqueue(owner, target, null);
    var old = claimRequired();
    jdbc.update(
        "UPDATE embedding_job SET lease_until='2000-01-01 00:00:00' WHERE document_id=?", target);
    var replacement = claimRequired();
    assertNotEquals(old.token(), replacement.token());
    assertEquals(old.runId(), replacement.runId());
    assertFalse(jobs.succeed(old, retrieval.executeBuild(old.plan())));
    assertTrue(jobs.succeed(replacement, retrieval.executeBuild(replacement.plan())));
  }

  @Test
  void defaultOffAndExplicitOptInDoNotBackfillExistingDocuments() {
    long existing = published();
    assertFalse(jobs.policy(owner, library).enabled());
    assertTrue(jobs.list(owner, library).isEmpty());
    jobs.policy(owner, library, true, 0);
    assertTrue(jobs.list(owner, library).isEmpty());
    long next = published();
    assertNotEquals(existing, next);
    assertEquals("AUTO", jobs.list(owner, library).getFirst().source());
    var lease = claimRequired();
    assertTrue(jobs.succeed(lease, retrieval.executeBuild(lease.plan())));
    assertEquals("READY", retrieval.documentIndex(owner, next).state());
  }

  @Test
  void policyChangeCancelsInflightAutoWorkAndChecksVersion() {
    jobs.policy(owner, library, true, 0);
    long target = published();
    var lease = claimRequired();
    assertEquals(
        409, assertThrows(ApiException.class, () -> jobs.policy(owner, library, false, 0)).status);
    jobs.policy(owner, library, false, 1);
    assertEquals("CANCELLED", jobs.list(owner, library).getFirst().state());
    assertFalse(jobs.succeed(lease, retrieval.executeBuild(lease.plan())));
    assertEquals("MISSING", retrieval.documentIndex(owner, target).state());
  }

  @Test
  void publishedRevisionSupersedesOldAutomaticWorker() {
    jobs.policy(owner, library, true, 0);
    long target = published();
    var beforeRecycle = claimRequired();
    governance.deleteDocument(owner, target, content.read(owner, target).version());
    long deletedVersion =
        jdbc.queryForObject(
            "SELECT version FROM knowledge_document WHERE id=?", Long.class, target);
    governance.restoreDocument(owner, target, deletedVersion);
    assertFalse(jobs.succeed(beforeRecycle, retrieval.executeBuild(beforeRecycle.plan())));
    var old = claimRequired();
    assertNotEquals(beforeRecycle.runId(), old.runId());
    long version = content.read(editor, target).version();
    long number =
        revisions.create(
            editor,
            target,
            version,
            "修订.txt",
            "虚构制度新版：差旅住宿上限已调整。".getBytes(StandardCharsets.UTF_8),
            "");
    revisions.transition(editor, target, number, revisionVersion(target, number), "submit");
    revisions.transition(owner, target, number, revisionVersion(target, number), "approve");
    assertFalse(jobs.succeed(old, retrieval.executeBuild(old.plan())));
    var latest = claimRequired();
    assertNotEquals(old.runId(), latest.runId());
    assertTrue(jobs.succeed(latest, retrieval.executeBuild(latest.plan())));
    assertEquals(
        retrieval.documentIndex(owner, target).contentRevision(),
        retrieval.documentIndex(owner, target).indexedRevision());
  }

  @Test
  void archivedLibraryPausesWithoutCallingProviderOrSpendingAttempts() {
    long target = published();
    jobs.enqueue(owner, target, null);
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    clearInvocations(embeddings);
    assertNull(jobs.claim());
    assertEquals(
        "PAUSED",
        jobs.list(owner, library).getFirst().state(),
        () ->
            jdbc.queryForList(
                        "SELECT document_id,state,next_attempt_at,CURRENT_TIMESTAMP(6) AS db_now"
                            + " FROM embedding_job")
                    .toString()
                + " java="
                + java.time.Instant.now());
    assertEquals(0, jobs.list(owner, library).getFirst().attempts());
    verify(embeddings, never()).embed(anyList());
    jdbc.update("UPDATE knowledge_library SET state='ACTIVE' WHERE id=?", library);
    due(target);
    assertNotNull(jobs.claim());
  }

  @Test
  void simultaneousWorkersReceiveOnlyOneLease() throws Exception {
    long target = published();
    jobs.enqueue(owner, target, null);
    var start = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var first =
          workers.submit(
              () -> {
                start.await();
                return jobs.claim();
              });
      var second =
          workers.submit(
              () -> {
                start.await();
                return jobs.claim();
              });
      start.countDown();
      var a = first.get(5, TimeUnit.SECONDS);
      var b = second.get(5, TimeUnit.SECONDS);
      assertTrue((a == null) != (b == null));
      var winner = a == null ? b : a;
      assertTrue(jobs.succeed(winner, retrieval.executeBuild(winner.plan())));
    }
  }

  @Test
  void archiveDuringModelCallPausesAndResumesWithoutPublishing() {
    long target = published();
    jobs.enqueue(owner, target, null);
    var lease = claimRequired();
    var vectors = retrieval.executeBuild(lease.plan());
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertThrows(ApiException.class, () -> jobs.succeed(lease, vectors));
    jobs.fail(lease, false);
    assertEquals("PAUSED", jobs.list(owner, library).getFirst().state());
    assertEquals("MISSING", retrieval.documentIndex(owner, target).state());
    jdbc.update("UPDATE knowledge_library SET state='ACTIVE' WHERE id=?", library);
    due(target);
    var resumed = claimRequired();
    assertTrue(jobs.succeed(resumed, retrieval.executeBuild(resumed.plan())));
  }

  @Test
  void removedIndexCancelsBackgroundRecreation() {
    long target = published();
    jobs.enqueue(owner, target, null);
    var lease = claimRequired();
    retrieval.remove(owner, target, change(retrieval.documentIndex(owner, target)));
    assertFalse(jobs.succeed(lease, retrieval.executeBuild(lease.plan())));
    assertEquals("CANCELLED", jobs.list(owner, library).getFirst().state());
  }

  @Test
  void revokedOrDisabledActorAndRestrictedDocumentNeverPublish() {
    long target = published();
    jobs.enqueue(owner, target, null);
    var lease = claimRequired();
    governance.access(
        owner, target, true, List.of(editorId), governance.access(owner, target).version());
    assertEquals(
        404,
        assertThrows(
                ApiException.class, () -> jobs.succeed(lease, retrieval.executeBuild(lease.plan())))
            .status);
    jobs.fail(lease, false);
    assertTrue(jobs.list(owner, library).isEmpty());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_embedding_chunk WHERE document_id=?",
            Integer.class,
            target));
    assertEquals(403, assertThrows(ApiException.class, () -> jobs.list(editor, library)).status);
  }

  @Test
  void restrictedBeforeClaimBlocksPersistentlyRatherThanRollingBackTheClaim() {
    long target = published();
    jobs.enqueue(owner, target, null);
    governance.access(
        owner, target, true, List.of(editorId), governance.access(owner, target).version());
    clearInvocations(embeddings);
    assertNull(jobs.claim());
    assertEquals(
        "BLOCKED",
        jdbc.queryForObject(
            "SELECT state FROM embedding_job WHERE document_id=?", String.class, target));
    verify(embeddings, never()).embed(anyList());
  }

  @Test
  void actorDisabledBeforeClaimDoesNotSendAnything() {
    long target = published();
    jobs.enqueue(owner, target, null);
    jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username=?", owner);
    clearInvocations(embeddings);
    assertNull(jobs.claim());
    verify(embeddings, never()).embed(anyList());
    assertEquals(
        "BLOCKED",
        jdbc.queryForObject(
            "SELECT state FROM embedding_job WHERE document_id=?", String.class, target));
  }

  @Test
  void failedAuditRollsBackPublicationAndTaskCompletionTogether() {
    long target = published();
    retrieval.index(owner, target, null);
    String old = retrieval.documentIndex(owner, target).buildId();
    jobs.enqueue(owner, target, null);
    var lease = claimRequired();
    doThrow(new IllegalStateException("synthetic audit outage"))
        .when(audit)
        .record(eq(owner), eq("DOCUMENT_EMBEDDING_INDEXED"), eq("DOCUMENT"), eq(target));
    assertThrows(
        IllegalStateException.class,
        () -> jobs.succeed(lease, retrieval.executeBuild(lease.plan())));
    assertEquals(old, retrieval.documentIndex(owner, target).buildId());
    assertEquals("RUNNING", jobs.list(owner, library).getFirst().state());
  }

  @Test
  void malformedVectorsCannotPartiallyReplaceOldIndex() {
    long target = published();
    retrieval.index(owner, target, null);
    var old = retrieval.documentIndex(owner, target);
    jobs.enqueue(owner, target, null);
    var lease = claimRequired();
    var invalid = new float[SiliconFlowEmbedding.DIMENSIONS];
    invalid[0] = Float.NaN;
    assertThrows(ApiException.class, () -> jobs.succeed(lease, List.of(invalid)));
    assertEquals(old, retrieval.documentIndex(owner, target));
    assertEquals("RUNNING", jobs.list(owner, library).getFirst().state());
  }

  @Test
  void providerCallHoldsNoTransactionAndRecycleCanFinishBeforeItReturns() throws Exception {
    long target = published();
    jobs.enqueue(owner, target, null);
    var lease = claimRequired();
    assertNotNull(
        lease,
        () ->
            jdbc.queryForList(
                        "SELECT document_id,state,next_attempt_at,CURRENT_TIMESTAMP(6) AS db_now"
                            + " FROM embedding_job")
                    .toString()
                + " java="
                + java.time.Instant.now());
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    doAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              entered.countDown();
              assertTrue(release.await(10, TimeUnit.SECONDS));
              var vector = new float[SiliconFlowEmbedding.DIMENSIONS];
              vector[0] = 1;
              return List.of(vector);
            })
        .when(embeddings)
        .embed(anyList());
    try (var workers = Executors.newFixedThreadPool(2)) {
      var model = workers.submit(() -> retrieval.executeBuild(lease.plan()));
      try {
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var recycle =
            workers.submit(
                () -> governance.deleteDocument(owner, target, lease.plan().documentVersion()));
        recycle.get(3, TimeUnit.SECONDS);
        release.countDown();
        var vectors = model.get(5, TimeUnit.SECONDS);
        assertThrows(ApiException.class, () -> jobs.succeed(lease, vectors));
        jobs.fail(lease, false);
        assertEquals(
            0,
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_embedding_chunk WHERE document_id=?",
                Integer.class,
                target));
      } finally {
        release.countDown();
      }
    }
  }
}
