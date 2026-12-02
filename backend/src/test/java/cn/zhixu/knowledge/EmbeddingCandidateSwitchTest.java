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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;

class EmbeddingCandidateSwitchTest extends EmbeddingTargetJobTest {
  @Autowired EmbeddingCandidateSwitch switching;
  private long source;
  private String activeBuild;

  private EmbeddingTargetJobs.Job ready() {
    fake();
    source = document(library, editor, "候选切换.txt", "完整候选校验。".repeat(60), true);
    retrieval.index(owner, source, null);
    activeBuild = retrieval.documentIndex(owner, source).buildId();
    migrations.save(owner, library, 0, SiliconFlowEmbedding.MODEL, 1024);
    var job = targetJobs.submit(owner, source, sources.metadata(source).version(), 1);
    doAnswer(
            call -> {
              List<String> texts = call.getArgument(0);
              return texts.stream()
                  .map(
                      t -> {
                        var v = new float[1024];
                        v[1] = 1;
                        return v;
                      })
                  .toList();
            })
        .when(embeddings)
        .embed(anyList());
    new EmbeddingTargetRunner(targetJobs, embeddings).process();
    assertEquals("SUCCEEDED", targetJobs.list(owner, source).getFirst().state());
    return targetJobs.list(owner, source).getFirst();
  }

  private int reject(org.junit.jupiter.api.function.Executable action) {
    return assertThrows(ApiException.class, action).status;
  }

  private void apply(EmbeddingCandidateSwitch.Preview p) {
    switching.apply(
        owner,
        source,
        p.generationId(),
        p.generationVersion(),
        p.documentVersion(),
        p.buildId(),
        p.token());
  }

  private String active() {
    return retrieval.documentIndex(owner, source).buildId();
  }

  @Test
  void previewIsReadOnlyAndSwitchPublishesEntireCandidateWithoutModelCalls() {
    var job = ready();
    clearInvocations(embeddings);
    int publications =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_index_publication WHERE document_id=?",
            Integer.class,
            source);
    var p = switching.preview(owner, source, job.generationId());
    assertTrue(p.canApply());
    assertEquals(activeBuild, active());
    assertEquals(
        publications,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_index_publication WHERE document_id=?",
            Integer.class,
            source));
    apply(p);
    assertNotEquals(activeBuild, active());
    verify(embeddings, never()).embed(anyList());
    var expected =
        jdbc.queryForList(
            "SELECT embedding FROM embedding_target_chunk WHERE generation_id=? ORDER BY"
                + " chunk_number",
            byte[].class,
            job.generationId());
    var actual =
        jdbc.queryForList(
            "SELECT embedding FROM document_embedding_chunk WHERE document_id=? ORDER BY"
                + " chunk_number",
            byte[].class,
            source);
    assertEquals(expected.size(), actual.size());
    for (int i = 0; i < actual.size(); i++) assertArrayEquals(expected.get(i), actual.get(i));
    assertEquals(active(), targetJobs.list(owner, source).getFirst().appliedBuildId());
  }

  @Test
  void validUnitVectorTamperingIsDetectedByImmutableSeal() {
    var job = ready();
    var vector = new float[1024];
    vector[2] = 1;
    jdbc.update(
        "UPDATE embedding_target_chunk SET embedding=? WHERE generation_id=? AND chunk_number=0",
        EmbeddingVectors.encode(SiliconFlowEmbedding.PROFILE, vector),
        job.generationId());
    assertEquals(409, reject(() -> switching.preview(owner, source, job.generationId())));
    assertEquals(activeBuild, active());
  }

  @Test
  void changedPositionsAndMissingChunksRejectCoverage() {
    var job = ready();
    jdbc.update(
        "UPDATE embedding_target_chunk SET end_offset=end_offset-1 WHERE generation_id=? AND"
            + " chunk_number=0",
        job.generationId());
    assertEquals(409, reject(() -> switching.preview(owner, source, job.generationId())));
    jdbc.update(
        "DELETE FROM embedding_target_chunk WHERE generation_id=? AND chunk_number=0",
        job.generationId());
    assertEquals(409, reject(() -> switching.preview(owner, source, job.generationId())));
    assertEquals(activeBuild, active());
  }

  @Test
  void legacyUnsealedCandidatesAndIncompatibleProfileCannotBeApplied() {
    var job = ready();
    jdbc.update(
        "UPDATE embedding_target_generation SET integrity_sha256=NULL WHERE id=?",
        job.generationId());
    assertEquals(409, reject(() -> switching.preview(owner, source, job.generationId())));
    jdbc.update(
        "UPDATE embedding_target_generation SET model='example/new',dimensions=1536 WHERE id=?",
        job.generationId());
    assertEquals(409, reject(() -> switching.preview(owner, source, job.generationId())));
    assertEquals(activeBuild, active());
  }

  @Test
  void staleTokenWrongVersionAndRepeatApplyCannotDoublePublish() {
    var job = ready();
    var p = switching.preview(owner, source, job.generationId());
    assertEquals(
        409,
        reject(
            () ->
                switching.apply(
                    owner,
                    source,
                    p.generationId(),
                    p.generationVersion() + 1,
                    p.documentVersion(),
                    p.buildId(),
                    p.token())));
    assertEquals(
        409,
        reject(
            () ->
                switching.apply(
                    owner,
                    source,
                    p.generationId(),
                    p.generationVersion(),
                    p.documentVersion(),
                    p.buildId(),
                    "0".repeat(64))));
    apply(p);
    String applied = active();
    assertEquals(409, reject(() -> apply(p)));
    assertEquals(applied, active());
  }

  @Test
  void permissionAndTargetChangesAfterPreviewRejectSwitch() {
    var job = ready();
    var p = switching.preview(owner, source, job.generationId());
    assertEquals(403, reject(() -> switching.preview(editor, source, job.generationId())));
    migrations.save(owner, library, 1, "example/other", 1536);
    assertEquals(409, reject(() -> apply(p)));
    assertEquals(activeBuild, active());
    governance.access(
        owner, source, true, List.of(editorId), governance.access(owner, source).version());
    assertEquals(404, reject(() -> switching.preview(owner, source, job.generationId())));
  }

  @Test
  void sourceOrActiveGenerationChangesInvalidateCandidatePlan() {
    var job = ready();
    var p = switching.preview(owner, source, job.generationId());
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", source);
    assertEquals(409, reject(() -> apply(p)));
    assertEquals(activeBuild, active());
  }

  @Test
  void unfinishedNormalJobsBlockSwitchAndCancellationRequiresNewPreview() {
    var job = ready();
    var p = switching.preview(owner, source, job.generationId());
    var normal = jobs.enqueue(owner, source, null);
    assertFalse(switching.preview(owner, source, job.generationId()).canApply());
    assertEquals(409, reject(() -> apply(p)));
    jobs.change(owner, source, normal.version(), false);
    assertEquals(409, reject(() -> apply(p)));
    apply(switching.preview(owner, source, job.generationId()));
    assertNotEquals(activeBuild, active());
  }

  @Test
  void auditFailureRollsBackActiveVectorsPublicationAndAppliedMarker() {
    var job = ready();
    var p = switching.preview(owner, source, job.generationId());
    int publications =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_index_publication WHERE document_id=?",
            Integer.class,
            source);
    doThrow(new IllegalStateException("fixture audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("EMBEDDING_CANDIDATE_APPLIED"), anyString(), eq(source));
    assertThrows(IllegalStateException.class, () -> apply(p));
    reset(audit);
    assertEquals(activeBuild, active());
    assertNull(targetJobs.list(owner, source).getFirst().appliedBuildId());
    assertEquals(
        publications,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_index_publication WHERE document_id=?",
            Integer.class,
            source));
  }

  @Test
  void preSwitchSnapshotCanRestoreOriginalIndexAfterSuccessfulApply() {
    var job = ready();
    var originalBytes =
        jdbc.queryForObject(
            "SELECT embedding FROM document_embedding_chunk WHERE document_id=? AND chunk_number=0",
            byte[].class,
            source);
    var current = retrieval.documentIndex(owner, source);
    var snapshot =
        snapshots.create(
            owner,
            source,
            new HybridAnswerRetrieval.IndexChange(current.documentVersion(), current.buildId()));
    apply(switching.preview(owner, source, job.generationId()));
    var switched = retrieval.documentIndex(owner, source);
    var check =
        snapshots.preview(
            owner,
            source,
            snapshot.id(),
            new HybridAnswerRetrieval.IndexChange(switched.documentVersion(), switched.buildId()));
    snapshots.restore(
        owner,
        source,
        snapshot.id(),
        new HybridAnswerRetrieval.IndexChange(switched.documentVersion(), switched.buildId()),
        check.token());
    var vector =
        jdbc.queryForObject(
            "SELECT embedding FROM document_embedding_chunk WHERE document_id=? AND chunk_number=0",
            byte[].class,
            source);
    assertArrayEquals(originalBytes, vector);
  }

  @Test
  void httpPreviewAndApplyRequireCsrfAndDoNotExposeCandidateVectors() throws Exception {
    var job = ready();
    var session = new MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, owner));
    String prefix =
        "/api/admin/embedding-index/documents/" + source + "/target-jobs/" + job.generationId();
    mvc.perform(post(prefix + "/switch-preview").with(user(owner)).session(session))
        .andExpect(status().isForbidden());
    mvc.perform(post(prefix + "/switch-preview").with(user(owner)).session(session).with(csrf()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.canApply").value(true))
        .andExpect(jsonPath("$.vectors").doesNotExist())
        .andExpect(jsonPath("$.plan").doesNotExist());
    mvc.perform(
            post(prefix + "/apply")
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isBadRequest());
  }
}
