package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import cn.zhixu.knowledge.search.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class EmbeddingTargetJobTest extends EmbeddingGenerationTest {
  @Autowired EmbeddingTargetJobs targetJobs;

  @org.junit.jupiter.api.BeforeEach
  void isolateCandidateQueue() {
    jdbc.update("DELETE FROM embedding_target_job");
  }

  private long source(String text) {
    fake();
    return document(library, editor, "候选构建.txt", text, true);
  }

  private EmbeddingTargetJobs.Job submit(long id) {
    if (migrations.configuration(owner, library).target().version() == 0)
      migrations.save(owner, library, 0, SiliconFlowEmbedding.MODEL, 1024);
    return targetJobs.submit(
        owner,
        id,
        sources.metadata(id).version(),
        migrations.configuration(owner, library).target().version());
  }

  private EmbeddingTargetRunner worker() {
    return new EmbeddingTargetRunner(targetJobs, embeddings);
  }

  private EmbeddingTargetJobs.Job state(long id) {
    return targetJobs.list(owner, id).getFirst();
  }

  private int reject(org.junit.jupiter.api.function.Executable task) {
    return assertThrows(ApiException.class, task).status;
  }

  private void due(String id) {
    jdbc.update(
        "UPDATE embedding_target_job SET next_attempt_at='2000-01-01 00:00:00' WHERE"
            + " generation_id=?",
        id);
  }

  @Test
  void independentlyBuildsLongCandidateInBoundedCallsOutsideTransactions() {
    long id = source("独立长文。".repeat(1800));
    retrieval.index(owner, id, null);
    var active = retrieval.documentIndex(owner, id).buildId();
    var job = submit(id);
    var calls = new ArrayList<Integer>();
    doAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              List<String> texts = call.getArgument(0);
              calls.add(texts.size());
              return texts.stream()
                  .map(
                      t -> {
                        var v = new float[1024];
                        v[0] = 1;
                        return v;
                      })
                  .toList();
            })
        .when(embeddings)
        .embed(anyList());
    for (int i = 0; i < 20 && !state(id).state().equals("SUCCEEDED"); i++) worker().process();
    assertEquals("SUCCEEDED", state(id).state());
    assertTrue(calls.size() > 1);
    assertTrue(calls.stream().allMatch(n -> n > 0 && n <= 32));
    assertEquals(active, retrieval.documentIndex(owner, id).buildId());
    assertEquals(
        state(id).totalChunks(),
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_chunk WHERE generation_id=?",
            Integer.class,
            job.generationId()));
  }

  @Test
  void duplicateSubmitAndStaleCommandsCannotDuplicateOrCancelNewWork() {
    long id = source("重复提交。");
    var job = submit(id);
    assertEquals(job.generationId(), submit(id).generationId());
    var lease = targetJobs.claim();
    assertNotNull(lease);
    assertEquals(
        409, reject(() -> targetJobs.change(owner, id, job.generationId(), job.version(), false)));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_job WHERE document_id=?", Integer.class, id));
  }

  @Test
  void cancellationDuringModelWaitFencesLateResultAndSupportsExplicitRetry() {
    long id = source("取消检查。");
    var job = submit(id);
    doAnswer(
            call -> {
              var current = state(id);
              targetJobs.change(owner, id, job.generationId(), current.version(), false);
              var v = new float[1024];
              v[0] = 1;
              return List.of(v);
            })
        .when(embeddings)
        .embed(anyList());
    worker().process();
    assertEquals("CANCELLED", state(id).state());
    assertEquals(0, state(id).completedChunks());
    fake();
    targetJobs.change(owner, id, job.generationId(), state(id).version(), true);
    worker().process();
    assertEquals("SUCCEEDED", state(id).state());
  }

  @Test
  void failedBatchRetriesOnlyRemainingChunksAndStopsAfterThreeFailures() {
    long id = source("分批失败。".repeat(1800));
    var job = submit(id);
    worker().process();
    assertEquals(32, state(id).completedChunks());
    doThrow(new SiliconFlowEmbedding.Unavailable()).when(embeddings).embed(anyList());
    for (int i = 0; i < 3; i++) {
      due(job.generationId());
      worker().process();
    }
    assertEquals("FAILED", state(id).state());
    assertEquals(32, state(id).completedChunks());
    assertEquals(3, state(id).attempts());
  }

  @Test
  void expiredLeaseCanBeReclaimedAndOriginalWorkerCannotAppend() {
    long id = source("租约检查。");
    var job = submit(id);
    var old = targetJobs.claim();
    jdbc.update(
        "UPDATE embedding_target_job SET lease_until='2000-01-01 00:00:00' WHERE generation_id=?",
        job.generationId());
    var next = targetJobs.claim();
    assertNotEquals(old.token(), next.token());
    var v = new float[1024];
    v[0] = 1;
    assertFalse(targetJobs.complete(old, List.of(v)));
    assertTrue(targetJobs.complete(next, List.of(v)));
    assertEquals("SUCCEEDED", state(id).state());
  }

  @Test
  void revokedSourceBlocksBeforeSendingAndHidesTaskList() {
    long id = source("撤权检查。");
    var job = submit(id);
    clearInvocations(embeddings);
    governance.access(owner, id, true, List.of(editorId), governance.access(owner, id).version());
    worker().process();
    verify(embeddings, never()).embed(anyList());
    assertEquals(
        "BLOCKED",
        jdbc.queryForObject(
            "SELECT state FROM embedding_target_job WHERE generation_id=?",
            String.class,
            job.generationId()));
    assertEquals(404, reject(() -> targetJobs.list(owner, id)));
  }

  @Test
  void changedActorIdentityAndTargetFenceQueuedRequests() {
    long id = source("身份检查。");
    var job = submit(id);
    clearInvocations(embeddings);
    jdbc.update("UPDATE app_user SET auth_version=auth_version+1 WHERE username=?", owner);
    worker().process();
    verify(embeddings, never()).embed(anyList());
    assertEquals("BLOCKED", state(id).state());
  }

  @Test
  void unconnectedTargetIsRejectedWithoutCandidateOrNetworkRequest() {
    long id = source("异构目标。");
    migrations.save(owner, library, 0, "example/new", 1536);
    clearInvocations(embeddings);
    assertEquals(409, reject(() -> submit(id)));
    verify(embeddings, never()).embed(anyList());
    assertTrue(targetJobs.list(owner, id).isEmpty());
  }

  @Test
  void activeJobMustBeCancelledBeforeCandidateDeletion() {
    long id = source("清理检查。");
    var job = submit(id);
    assertEquals(409, reject(() -> targetJobs.delete(owner, id, job.generationId(), 0)));
    targetJobs.change(owner, id, job.generationId(), job.version(), false);
    targetJobs.delete(owner, id, job.generationId(), 0);
    assertTrue(targetJobs.list(owner, id).isEmpty());
    assertNull(targetJobs.claim());
  }

  @Test
  void modelResponseAfterRevocationCannotCommitCandidate() {
    long id = source("等待撤权。");
    var job = submit(id);
    doAnswer(
            call -> {
              governance.access(
                  owner, id, true, List.of(editorId), governance.access(owner, id).version());
              var v = new float[1024];
              v[0] = 1;
              return List.of(v);
            })
        .when(embeddings)
        .embed(anyList());
    worker().process();
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_chunk WHERE generation_id=?",
            Integer.class,
            job.generationId()));
    assertEquals(
        "BLOCKED",
        jdbc.queryForObject(
            "SELECT state FROM embedding_target_job WHERE generation_id=?",
            String.class,
            job.generationId()));
  }

  @Test
  void submitAuditFailureRollsBackCandidateAndQueue() {
    long id = source("提交事务。");
    migrations.save(owner, library, 0, SiliconFlowEmbedding.MODEL, 1024);
    doThrow(new IllegalStateException("fixture"))
        .when(audit)
        .record(eq(owner), eq("EMBEDDING_TARGET_QUEUED"), anyString(), eq(id));
    assertThrows(IllegalStateException.class, () -> submit(id));
    reset(audit);
    assertTrue(targetJobs.list(owner, id).isEmpty());
    assertTrue(generations.list(owner, id).isEmpty());
  }

  @Test
  void webApiRequiresCsrfAndReturnsMinimalTaskFields() throws Exception {
    long id = source("接口检查。");
    var session = new MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, owner));
    migrations.save(owner, library, 0, SiliconFlowEmbedding.MODEL, 1024);
    String path = "/api/admin/embedding-index/documents/" + id + "/target-jobs";
    String body =
        "{\"documentVersion\":" + sources.metadata(id).version() + ",\"targetVersion\":1}";
    mvc.perform(
            post(path)
                .with(user(owner))
                .session(session)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(path)
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.state").value("QUEUED"))
        .andExpect(jsonPath("$.texts").doesNotExist())
        .andExpect(jsonPath("$.leaseToken").doesNotExist());
    assertEquals(403, reject(() -> targetJobs.list(editor, id)));
  }
}
