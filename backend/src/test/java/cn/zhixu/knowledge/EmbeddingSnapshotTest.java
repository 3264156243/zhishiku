package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.search.EmbeddingSnapshotService;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

/** Snapshot safety and transactional restore; all vectors are synthetic, no real model calls. */
class EmbeddingSnapshotTest extends EmbeddingPublicationTest {
  @Autowired EmbeddingSnapshotService snapshots;

  private long indexed() {
    fake();
    long id = document(library, editor, "快照.txt", "差旅制度。" + UUID.randomUUID(), true);
    retrieval.index(owner, id, null);
    return id;
  }

  private cn.zhixu.knowledge.search.HybridAnswerRetrieval.IndexChange expected(long id) {
    return change(retrieval.documentIndex(owner, id));
  }

  private EmbeddingSnapshotService.Snapshot save(long id) {
    return snapshots.create(owner, id, expected(id));
  }

  private String vectors(long id) {
    return jdbc.query(
            "SELECT embedding FROM document_embedding_chunk WHERE document_id=? ORDER BY"
                + " chunk_number",
            (row, n) -> HexFormat.of().formatHex(row.getBytes(1)),
            id)
        .toString();
  }

  private int error(org.junit.jupiter.api.function.Executable action) {
    return assertThrows(ApiException.class, action).status;
  }

  @Test
  void savesIndependentVectorsIdempotentlyAndRestoresWithoutModelCalls() {
    long id = indexed();
    var original = retrieval.documentIndex(owner, id);
    String bytes = vectors(id);
    var snapshot = save(id);
    assertEquals(snapshot, save(id));
    assertEquals(1, snapshots.list(owner, id).size());
    retrieval.index(owner, id, null);
    var before = retrieval.documentIndex(owner, id);
    var preview = snapshots.preview(owner, id, snapshot.id(), expected(id));
    assertTrue(preview.canRestore());
    assertTrue(preview.blockers().isEmpty());
    clearInvocations(embeddings);
    snapshots.restore(owner, id, snapshot.id(), expected(id), preview.token());
    var after = retrieval.documentIndex(owner, id);
    assertNotEquals(before.buildId(), after.buildId());
    assertNotEquals(original.buildId(), after.buildId());
    assertEquals(bytes, vectors(id));
    assertEquals(3, retrieval.publications(owner, id, null).items().size());
    assertEquals(
        1,
        retrieval.publications(owner, id, null).items().stream().filter(p -> p.current()).count());
    assertEquals(before.documentVersion(), after.documentVersion());
    verify(embeddings, never()).embed(anyList());
  }

  @Test
  void previewDoesNotMutateAndRestoreFencesOutstandingWorkerAndClearsStage() {
    long id = indexed();
    var s = save(id);
    var before = retrieval.documentIndex(owner, id);
    jobs.enqueue(owner, id, null);
    var lease = jobs.claim();
    var vectors = retrieval.executeBuild(lease.plan());
    assertTrue(jobs.stage(lease, 0, vectors));
    var preview = snapshots.preview(owner, id, s.id(), expected(id));
    assertEquals(before, retrieval.documentIndex(owner, id));
    assertEquals("RUNNING", jobs.list(owner, library).getFirst().state());
    snapshots.restore(owner, id, s.id(), expected(id), preview.token());
    assertEquals("CANCELLED", jobs.list(owner, library).getFirst().state());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_job_stage WHERE document_id=?", Integer.class, id));
    assertFalse(jobs.succeed(lease, vectors));
  }

  @Test
  void rejectsChangedBodyEvenWhenOldVectorSnapshotExists() {
    long id = indexed();
    var s = save(id);
    jdbc.update(
        "UPDATE knowledge_document SET content_revision=content_revision+1,version=version+1 WHERE"
            + " id=?",
        id);
    var p = snapshots.preview(owner, id, s.id(), expected(id));
    assertFalse(p.canRestore());
    assertTrue(p.blockers().stream().anyMatch(v -> v.contains("正文版本")));
    assertEquals(409, error(() -> snapshots.restore(owner, id, s.id(), expected(id), p.token())));
  }

  @Test
  void rejectsCorruptBytesMissingChunksAndWrongMetadata() {
    long id = indexed();
    var s = save(id);
    jdbc.update(
        "UPDATE embedding_snapshot_chunk SET start_offset=start_offset+1 WHERE snapshot_id=?",
        s.id());
    assertFalse(snapshots.preview(owner, id, s.id(), expected(id)).canRestore());
    jdbc.update(
        "UPDATE embedding_snapshot_chunk SET embedding=? WHERE snapshot_id=?",
        new byte[4096],
        s.id());
    assertFalse(snapshots.preview(owner, id, s.id(), expected(id)).canRestore());
    jdbc.update("DELETE FROM embedding_snapshot_chunk WHERE snapshot_id=?", s.id());
    assertFalse(snapshots.preview(owner, id, s.id(), expected(id)).canRestore());
    jdbc.update(
        "UPDATE embedding_index_snapshot SET model='incompatible',dimensions=768 WHERE id=?",
        s.id());
    var preview = snapshots.preview(owner, id, s.id(), expected(id));
    assertFalse(preview.canRestore());
    assertTrue(preview.blockers().stream().anyMatch(v -> v.contains("模型或维度")));
  }

  @Test
  void staleUiAndPreviewTokenCannotOverwriteAnotherGeneration() {
    long id = indexed();
    var s = save(id);
    var old = expected(id);
    var p = snapshots.preview(owner, id, s.id(), old);
    assertEquals(409, error(() -> snapshots.restore(owner, id, s.id(), old, "0".repeat(64))));
    retrieval.index(owner, id, null);
    assertEquals(409, error(() -> snapshots.create(owner, id, old)));
    assertEquals(409, error(() -> snapshots.restore(owner, id, s.id(), old, p.token())));
    assertEquals(409, error(() -> snapshots.restore(owner, id, s.id(), expected(id), p.token())));
  }

  @Test
  void auditFailureRollsBackCreateAndRestoreWithTasksAndPublication() {
    long id = indexed();
    doThrow(new IllegalStateException("fixture audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("DOCUMENT_EMBEDDING_SNAPSHOT_CREATED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> save(id));
    assertTrue(snapshots.list(owner, id).isEmpty());
    reset(audit);
    var s = save(id);
    jobs.enqueue(owner, id, null);
    var before = retrieval.documentIndex(owner, id);
    var p = snapshots.preview(owner, id, s.id(), expected(id));
    doThrow(new IllegalStateException("fixture audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("EMBEDDING_SNAPSHOT_RESTORE_SOURCE"), anyString(), any());
    assertThrows(
        IllegalStateException.class,
        () -> snapshots.restore(owner, id, s.id(), expected(id), p.token()));
    assertEquals(before, retrieval.documentIndex(owner, id));
    assertEquals("QUEUED", jobs.list(owner, library).getFirst().state());
    assertEquals(1, retrieval.publications(owner, id, null).items().size());
  }

  @Test
  void archivedLibraryAndInactiveDocumentCannotRestore() {
    long id = indexed();
    var s = save(id);
    var p = snapshots.preview(owner, id, s.id(), expected(id));
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertFalse(snapshots.preview(owner, id, s.id(), expected(id)).canRestore());
    assertEquals(409, error(() -> snapshots.restore(owner, id, s.id(), expected(id), p.token())));
    jdbc.update("UPDATE knowledge_library SET state='ACTIVE' WHERE id=?", library);
    jdbc.update("UPDATE knowledge_document SET status='DRAFT' WHERE id=?", id);
    assertFalse(snapshots.preview(owner, id, s.id(), expected(id)).canRestore());
  }

  @Test
  void currentAclAndDocumentScopeProtectAllSnapshotOperations() {
    long id = indexed(), other = indexed();
    var s = save(id);
    assertEquals(404, error(() -> snapshots.preview(owner, other, s.id(), expected(other))));
    assertEquals(403, error(() -> snapshots.list(editor, id)));
    var old = expected(id);
    var p = snapshots.preview(owner, id, s.id(), old);
    governance.access(owner, id, true, List.of(editorId), governance.access(owner, id).version());
    assertEquals(404, error(() -> snapshots.list(owner, id)));
    assertEquals(404, error(() -> snapshots.create(owner, id, old)));
    assertEquals(404, error(() -> snapshots.preview(owner, id, s.id(), old)));
    assertEquals(404, error(() -> snapshots.restore(owner, id, s.id(), old, p.token())));
  }

  @Test
  void removalRetainsSnapshotAndAllowsCompatibleRecovery() {
    long id = indexed();
    var s = save(id);
    retrieval.remove(owner, id, expected(id));
    assertEquals(1, snapshots.list(owner, id).size());
    var p = snapshots.preview(owner, id, s.id(), expected(id));
    assertTrue(p.canRestore());
    snapshots.restore(owner, id, s.id(), expected(id), p.token());
    assertEquals("READY", retrieval.documentIndex(owner, id).state());
  }

  @Test
  void changedChunkPolicyIsVisibleButCompatibleSnapshotKeepsItsOriginalPolicy() {
    long id = indexed();
    var s = save(id);
    doReturn(
            new cn.zhixu.knowledge.conversation.CitationLocator.PartitionPolicy(
                "future-policy", 64, 32))
        .when(locator)
        .partitionPolicy();
    var p = snapshots.preview(owner, id, s.id(), expected(id));
    assertTrue(p.canRestore());
    assertFalse(p.chunkingMatchesCurrent());
    snapshots.restore(owner, id, s.id(), expected(id), p.token());
    assertEquals(s.chunking(), retrieval.documentIndex(owner, id).publication().chunking());
  }

  @Test
  void capacityRecheckedAtRestoreAndManualCopiesAreBoundedWithoutAutomaticCleanup() {
    long id = indexed();
    var s = save(id);
    for (int i = 1; i < 10; i++) {
      retrieval.index(owner, id, null);
      save(id);
    }
    retrieval.index(owner, id, null);
    assertEquals(409, error(() -> save(id)));
    assertEquals(10, snapshots.list(owner, id).size());
    assertTrue(snapshots.list(owner, id).stream().anyMatch(v -> v.id().equals(s.id())));
    long other = indexed();
    byte[] vector = new byte[4096];
    for (int i = 1; i <= 1024; i++)
      jdbc.update(
          "INSERT INTO"
              + " document_embedding_chunk(document_id,chunk_number,content_revision,segment_index,start_offset,end_offset,embedding,build_id)"
              + " VALUES (?,?,1,-1,0,1,?,'fixture')",
          other,
          i,
          vector);
    assertFalse(snapshots.preview(owner, id, s.id(), expected(id)).canRestore());
  }

  @Test
  void endpointsValidateRevisionAndDoNotExposeVectorsOrIntegrityHash() throws Exception {
    long id = indexed();
    var s = save(id);
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, owner));
    String path = "/api/admin/embedding-index/documents/" + id + "/snapshots";
    mvc.perform(get(path).with(user(owner)).session(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(s.id()))
        .andExpect(jsonPath("$[0].embedding").doesNotExist())
        .andExpect(jsonPath("$[0].integrity_sha256").doesNotExist());
    mvc.perform(
            post(path)
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post(path + "/" + s.id() + "/restore")
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"documentVersion\":0,\"token\":\"bad\"}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void manualDeletePreservesCurrentIndexAndFreezeBlocksDeletion() {
    long id = indexed();
    var s = save(id);
    var before = retrieval.documentIndex(owner, id);
    jdbc.update(
        "INSERT INTO"
            + " document_retention_hold(document_id,active,version,reason,changed_by,changed_at)"
            + " VALUES (?,TRUE,1,'fixture hold',?,CURRENT_TIMESTAMP(6))",
        id,
        owner);
    assertEquals(409, error(() -> snapshots.delete(owner, id, s.id(), expected(id))));
    jdbc.update("UPDATE document_retention_hold SET active=FALSE WHERE document_id=?", id);
    snapshots.delete(owner, id, s.id(), expected(id));
    assertTrue(snapshots.list(owner, id).isEmpty());
    assertEquals(before, retrieval.documentIndex(owner, id));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_snapshot_chunk WHERE snapshot_id=?",
            Integer.class,
            s.id()));
  }
}
