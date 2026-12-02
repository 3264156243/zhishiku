package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.model.*;
import cn.zhixu.knowledge.search.EmbeddingGenerationStore;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class EmbeddingGenerationTest extends EmbeddingMigrationTest {
  @Autowired EmbeddingGenerationStore generations;
  @Autowired cn.zhixu.knowledge.content.ContentRepository sources;

  private long source(String text) {
    fake();
    return document(library, editor, "目标代际.txt", text, true);
  }

  private EmbeddingGenerationStore.Generation create(long id, int dimensions) {
    migrations.save(owner, library, 0, "example/target", dimensions);
    return generations.create(owner, id, sources.metadata(id).version(), 1);
  }

  private List<float[]> vectors(int count, int dimensions) {
    var list = new ArrayList<float[]>();
    for (int i = 0; i < count; i++) {
      var v = new float[dimensions];
      v[0] = 1;
      list.add(v);
    }
    return list;
  }

  private int rejected(org.junit.jupiter.api.function.Executable action) {
    return assertThrows(ApiException.class, action).status;
  }

  @Test
  void stores4096DimensionsWithoutChangingActiveIndexOrCallingModel() {
    long id = source("独立目标。");
    retrieval.index(owner, id, null);
    var active = retrieval.documentIndex(owner, id);
    var g = create(id, 4096);
    clearInvocations(embeddings);
    assertEquals("BUILDING", g.state());
    var done = generations.append(owner, g.id(), 0, g.profile(), 0, vectors(g.totalChunks(), 4096));
    assertEquals("READY", done.state());
    assertEquals(1, done.version());
    assertEquals(g.profile().identity(), done.profileSha256());
    assertEquals(
        16384,
        jdbc.queryForObject(
            "SELECT LENGTH(embedding) FROM embedding_target_chunk WHERE generation_id=?",
            Integer.class,
            g.id()));
    assertEquals(active.buildId(), retrieval.documentIndex(owner, id).buildId());
    verify(embeddings, never()).embed(anyList());
  }

  @Test
  void checkpointsOnlySequentialBatchesAndRejectsDuplicateSubmission() {
    long id = source("段落。".repeat(3000));
    var g = create(id, 1536);
    assertTrue(g.totalChunks() > 32);
    var next = generations.append(owner, g.id(), 0, g.profile(), 0, vectors(32, 1536));
    assertEquals(32, next.completedChunks());
    assertEquals("BUILDING", next.state());
    assertEquals(
        409,
        rejected(() -> generations.append(owner, g.id(), 0, g.profile(), 0, vectors(32, 1536))));
    var done =
        generations.append(owner, g.id(), 1, g.profile(), 32, vectors(g.totalChunks() - 32, 1536));
    assertEquals("READY", done.state());
    assertEquals(
        409,
        rejected(() -> generations.append(owner, g.id(), 2, g.profile(), 0, vectors(1, 1536))));
  }

  @Test
  void mismatchedAndInvalidVectorsCannotWritePartialBatch() {
    long id = source("数据检查。".repeat(100));
    var g = create(id, 1536);
    assertEquals(
        409,
        rejected(
            () ->
                generations.append(
                    owner,
                    g.id(),
                    0,
                    new EmbeddingProfile("other", "example/target", 1536),
                    0,
                    vectors(1, 1536))));
    var batch = vectors(2, 1536);
    batch.get(1)[0] = Float.NaN;
    assertEquals(502, rejected(() -> generations.append(owner, g.id(), 0, g.profile(), 0, batch)));
    assertEquals(0, generations.get(owner, g.id()).completedChunks());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_chunk WHERE generation_id=?",
            Integer.class,
            g.id()));
  }

  @Test
  void targetAndSourceChangesFenceLateWrites() {
    long id = source("版本检查。");
    var g = create(id, 768);
    migrations.save(owner, library, 1, "example/new", 768);
    assertEquals(
        409, rejected(() -> generations.append(owner, g.id(), 0, g.profile(), 0, vectors(1, 768))));
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", id);
    assertEquals(409, rejected(() -> generations.create(owner, id, g.documentVersion(), 2)));
  }

  @Test
  void revocationAndArchiveBlockCandidateAccessOrWrites() {
    long id = source("权限检查。");
    var g = create(id, 128);
    assertEquals(403, rejected(() -> generations.get(editor, g.id())));
    governance.access(owner, id, true, List.of(editorId), governance.access(owner, id).version());
    assertEquals(404, rejected(() -> generations.get(owner, g.id())));
    governance.access(owner, id, false, List.of(), governance.access(owner, id).version());
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertNotNull(generations.get(owner, g.id()));
    assertThrows(
        ApiException.class,
        () -> generations.append(owner, g.id(), 0, g.profile(), 0, vectors(1, 128)));
  }

  @Test
  void auditFailureRollsBackCreationBatchAndDeletion() {
    long id = source("审计事务。");
    var g = create(id, 768);
    doThrow(new IllegalStateException("fixture"))
        .when(audit)
        .record(anyString(), anyString(), anyString(), anyLong());
    assertThrows(
        IllegalStateException.class,
        () -> generations.append(owner, g.id(), 0, g.profile(), 0, vectors(1, 768)));
    assertEquals(0, generations.get(owner, g.id()).completedChunks());
    assertThrows(IllegalStateException.class, () -> generations.delete(owner, g.id(), 0));
    assertNotNull(generations.get(owner, g.id()));
    assertThrows(
        IllegalStateException.class, () -> generations.create(owner, id, g.documentVersion(), 1));
    reset(audit);
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_generation WHERE document_id=?",
            Integer.class,
            id));
  }

  @Test
  void frozenCandidatesAreRetainedAndDeleteCascadesOnlyCandidateChunks() {
    long id = source("冻结检查。");
    retrieval.index(owner, id, null);
    var active = retrieval.documentIndex(owner, id).buildId();
    var g = create(id, 4096);
    g = generations.append(owner, g.id(), 0, g.profile(), 0, vectors(1, 4096));
    var done = g;
    jdbc.update(
        "INSERT INTO"
            + " document_retention_hold(document_id,active,version,reason,changed_by,changed_at)"
            + " VALUES (?,TRUE,1,'fixture',?,CURRENT_TIMESTAMP(6))",
        id,
        owner);
    assertEquals(409, rejected(() -> generations.delete(owner, done.id(), done.version())));
    jdbc.update("UPDATE document_retention_hold SET active=FALSE WHERE document_id=?", id);
    assertEquals(409, rejected(() -> generations.delete(owner, done.id(), 0)));
    generations.delete(owner, g.id(), g.version());
    assertEquals(404, rejected(() -> generations.get(owner, done.id())));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_chunk WHERE generation_id=?",
            Integer.class,
            g.id()));
    assertEquals(active, retrieval.documentIndex(owner, id).buildId());
  }

  @Test
  void candidateCountAndReservedLibraryCapacityAreBounded() {
    long id = source("容量检查。");
    var g = create(id, 768);
    generations.create(owner, id, g.documentVersion(), 1);
    assertEquals(409, rejected(() -> generations.create(owner, id, g.documentVersion(), 1)));
    jdbc.update("UPDATE embedding_target_generation SET total_chunks=512 WHERE document_id=?", id);
    long another = source("额外资料。");
    assertEquals(
        409,
        rejected(() -> generations.create(owner, another, sources.metadata(another).version(), 1)));
  }

  @Test
  void damagedCheckpointCannotBeCompleted() {
    long id = source("恢复检查。".repeat(2000));
    var g = create(id, 768);
    generations.append(owner, g.id(), 0, g.profile(), 0, vectors(32, 768));
    jdbc.update(
        "UPDATE embedding_target_chunk SET embedding=? WHERE generation_id=? AND chunk_number=0",
        new byte[3072],
        g.id());
    assertEquals(
        409,
        rejected(() -> generations.append(owner, g.id(), 1, g.profile(), 32, vectors(1, 768))));
    assertEquals(32, generations.get(owner, g.id()).completedChunks());
  }
}
