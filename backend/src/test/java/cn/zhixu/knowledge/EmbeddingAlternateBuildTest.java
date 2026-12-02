package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.model.EmbeddingProfile;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import cn.zhixu.knowledge.search.EmbeddingTargetJobs;
import cn.zhixu.knowledge.search.EmbeddingTargetRunner;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class EmbeddingAlternateBuildTest extends EmbeddingMigrationProbeTest {
  private static final EmbeddingProfile TARGET =
      new EmbeddingProfile("siliconflow", "fixture/build-next", 1536);

  private long source(boolean longText) {
    fake();
    long doc =
        document(
            library,
            editor,
            "候选模型资料.txt",
            (longText ? "差旅制度与测试审批记录。".repeat(1200) : "差旅制度。") + UUID.randomUUID(),
            true);
    retrieval.index(owner, doc, null);
    doReturn(true).when(embeddings).supportsProbe(TARGET);
    doNothing().when(embeddings).probe(TARGET);
    migrations.save(owner, library, 0, TARGET.provider(), TARGET.model(), TARGET.dimensions());
    return doc;
  }

  private void allow() {
    doReturn(true).when(embeddings).approvesCandidate(library, TARGET);
  }

  private EmbeddingTargetJobs.Job enqueue(long doc) {
    return targetJobs.submit(owner, doc, sources.metadata(doc).version(), 1);
  }

  private EmbeddingTargetJobs.Job job(long doc) {
    return targetJobs.list(owner, doc).getFirst();
  }

  private int deny(org.junit.jupiter.api.function.Executable action) {
    return assertThrows(ApiException.class, action).status;
  }

  private List<float[]> vectors(int count) {
    return java.util.stream.IntStream.range(0, count)
        .mapToObj(
            i -> {
              float[] vector = new float[TARGET.dimensions()];
              vector[3] = 1;
              return vector;
            })
        .toList();
  }

  private void processDue(EmbeddingTargetRunner runner, String generation) {
    jdbc.update(
        "UPDATE embedding_target_job SET next_attempt_at='2000-01-01 00:00:00' WHERE"
            + " generation_id=?",
        generation);
    runner.process();
  }

  @Test
  void requiresBothDeploymentApprovalAndSuccessfulProbeForThisTargetVersion() {
    long doc = source(false);
    assertTrue(probes.check(owner, library, 1).passed());
    assertFalse(migrations.configuration(owner, library).targetBuildAvailable());
    assertEquals(409, deny(() -> enqueue(doc)));
    allow();
    assertTrue(migrations.configuration(owner, library).targetBuildAvailable());
    migrations.save(owner, library, 1, "fixture/temporary", 1536);
    migrations.save(owner, library, 2, TARGET.model(), TARGET.dimensions());
    assertTrue(migrations.configuration(owner, library).targetBuildApproved());
    assertFalse(migrations.configuration(owner, library).targetBuildAvailable());
    assertEquals(
        409, deny(() -> targetJobs.submit(owner, doc, sources.metadata(doc).version(), 3)));
    verify(embeddings, never()).embedCandidate(anyLong(), any(), anyList());
  }

  @Test
  void buildsBoundedAlternateBatchesAndSealsCandidateWhilePrimaryStillRetrieves() {
    long doc = source(true);
    allow();
    assertTrue(probes.check(owner, library, 1).passed());
    var before = retrieval.documentIndex(owner, doc);
    clearInvocations(embeddings);
    var submitted = enqueue(doc);
    assertTrue(submitted.totalChunks() > 21);
    assertEquals(TARGET, submitted.profile());
    var batches = new ArrayList<Integer>();
    doAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              var texts = call.<List<String>>getArgument(2);
              assertTrue(
                  texts.stream()
                      .allMatch(t -> !t.isBlank() && t.codePointCount(0, t.length()) <= 256));
              batches.add(texts.size());
              return vectors(texts.size());
            })
        .when(embeddings)
        .embedCandidate(eq(library), eq(TARGET), anyList());
    var runner = new EmbeddingTargetRunner(targetJobs, embeddings);
    for (int i = 0; i < (submitted.totalChunks() + 20) / 21; i++)
      processDue(runner, submitted.generationId());
    assertEquals("SUCCEEDED", job(doc).state());
    assertEquals(21, batches.getFirst());
    assertEquals(submitted.totalChunks(), batches.stream().mapToInt(Integer::intValue).sum());
    assertEquals(
        6144,
        jdbc.queryForObject(
            "SELECT MIN(LENGTH(embedding)) FROM embedding_target_chunk WHERE generation_id=?",
            Integer.class,
            submitted.generationId()));
    assertNotNull(generations.get(owner, submitted.generationId()).integritySha256());
    assertEquals(before, retrieval.documentIndex(owner, doc));
    assertEquals(409, deny(() -> switching.preview(owner, doc, submitted.generationId())));
    assertFalse(librarySwitch.preview(owner, library, 1).canApply());
    verify(embeddings, never()).embed(anyList());
    var query =
        retrieval.prepareQuery(owner, "差旅", List.of(library), List.of(library), "fulltext", true);
    assertEquals(SiliconFlowEmbedding.PROFILE, query.profile());
    assertFalse(retrieval.matchesForQuery(owner, query, retrieval.executeQuery(query)).isEmpty());
  }

  @Test
  void temporaryFailureResumesFromSameCheckpointWithTheSameProfile() {
    long doc = source(true);
    allow();
    probes.check(owner, library, 1);
    var submitted = enqueue(doc);
    var calls = new AtomicInteger();
    var inputs = new ArrayList<List<String>>();
    doAnswer(
            call -> {
              var texts = call.<List<String>>getArgument(2);
              inputs.add(texts);
              if (calls.incrementAndGet() == 2) throw new SiliconFlowEmbedding.Unavailable();
              return vectors(texts.size());
            })
        .when(embeddings)
        .embedCandidate(eq(library), eq(TARGET), anyList());
    var runner = new EmbeddingTargetRunner(targetJobs, embeddings);
    processDue(runner, submitted.generationId());
    processDue(runner, submitted.generationId());
    assertEquals("RETRY_WAIT", job(doc).state());
    assertEquals(21, job(doc).completedChunks());
    for (int i = 1; i < (submitted.totalChunks() + 20) / 21; i++)
      processDue(runner, submitted.generationId());
    assertEquals(inputs.get(1), inputs.get(2));
    assertEquals("SUCCEEDED", job(doc).state());
    assertEquals(submitted.totalChunks(), job(doc).completedChunks());
  }

  @Test
  void lateModelResponseAfterDocumentRevocationCannotWriteAnyCandidateSegment() {
    long doc = source(false);
    allow();
    probes.check(owner, library, 1);
    var submitted = enqueue(doc);
    doAnswer(
            call -> {
              governance.access(
                  owner, doc, true, List.of(editorId), governance.access(owner, doc).version());
              return vectors(1);
            })
        .when(embeddings)
        .embedCandidate(eq(library), eq(TARGET), anyList());
    new EmbeddingTargetRunner(targetJobs, embeddings).process();
    assertEquals(
        "BLOCKED",
        jdbc.queryForObject(
            "SELECT state FROM embedding_target_job WHERE generation_id=?",
            String.class,
            submitted.generationId()));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_chunk WHERE generation_id=?",
            Integer.class,
            submitted.generationId()));
  }

  @Test
  void failedRecheckInvalidatesQueuedWorkAndAnOlderProbeCannotReplaceIt() {
    long doc = source(false);
    allow();
    probes.check(owner, library, 1);
    var submitted = enqueue(doc);
    var calls = new AtomicInteger();
    doAnswer(
            call -> {
              if (calls.incrementAndGet() == 1) {
                assertFalse(probes.check(owner, library, 1).passed());
                return null;
              }
              throw new SiliconFlowEmbedding.Unavailable();
            })
        .when(embeddings)
        .probe(TARGET);
    assertEquals(409, deny(() -> probes.check(owner, library, 1)));
    assertFalse(migrations.configuration(owner, library).targetBuildAvailable());
    new EmbeddingTargetRunner(targetJobs, embeddings).process();
    assertEquals("BLOCKED", job(doc).state());
    assertEquals(
        409,
        deny(
            () ->
                targetJobs.change(owner, doc, submitted.generationId(), job(doc).version(), true)));
    verify(embeddings, never()).embedCandidate(anyLong(), any(), anyList());
  }
}
