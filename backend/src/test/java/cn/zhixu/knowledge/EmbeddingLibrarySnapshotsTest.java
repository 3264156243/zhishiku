package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.search.EmbeddingLibrarySnapshots;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;

class EmbeddingLibrarySnapshotsTest extends EmbeddingLibrarySwitchTest {
  @Autowired EmbeddingLibrarySnapshots librarySnapshots;

  private long indexed(String name) {
    long document = document(library, editor, name + ".txt", name + UUID.randomUUID(), true);
    retrieval.index(owner, document, null);
    return document;
  }

  private List<String> builds(long document) {
    return jdbc.queryForList(
        "SELECT DISTINCT build_id FROM document_embedding_chunk WHERE document_id=?",
        String.class,
        document);
  }

  private List<String> vectors(long document) {
    return jdbc.query(
        "SELECT embedding FROM document_embedding_chunk WHERE document_id=? ORDER BY chunk_number",
        (row, index) -> HexFormat.of().formatHex(row.getBytes(1)),
        document);
  }

  private void assertStatus(int code, org.junit.jupiter.api.function.Executable work) {
    assertEquals(code, assertThrows(ApiException.class, work).status);
  }

  @Test
  void copiesConsistentGenerationAndRestoresAllDocumentsWithoutModelCalls() {
    fake();
    long first = indexed("手册"), second = indexed("流程");
    var initial = vectors(first);
    var initialSecond = vectors(second);
    var single = snapshots.create(owner, first, change(retrieval.documentIndex(owner, first)));
    var saved = librarySnapshots.create(owner, library);
    assertEquals(saved, librarySnapshots.create(owner, library));
    assertEquals(2, saved.documents());
    assertEquals(1, snapshots.list(owner, first).size());
    retrieval.index(owner, first, null);
    retrieval.index(owner, second, null);
    var firstBefore = builds(first);
    var secondBefore = builds(second);
    var preview = librarySnapshots.preview(owner, library, saved.id());
    assertTrue(preview.canRestore(), preview.blockers().toString());
    assertEquals(firstBefore, builds(first));
    assertEquals(secondBefore, builds(second));
    assertStatus(409, () -> librarySnapshots.restore(owner, library, saved.id(), "0".repeat(64)));
    clearInvocations(embeddings);
    var restored = librarySnapshots.restore(owner, library, saved.id(), preview.token());
    assertEquals(2, restored.documents());
    assertNotEquals(firstBefore, builds(first));
    assertNotEquals(secondBefore, builds(second));
    assertEquals(initial, vectors(first));
    assertEquals(initialSecond, vectors(second));
    verify(embeddings, never()).embed(anyList());
    assertStatus(409, () -> librarySnapshots.restore(owner, library, saved.id(), preview.token()));
    assertStatus(
        409,
        () ->
            snapshots.delete(
                owner, first, single.id(), change(retrieval.documentIndex(owner, first))));
    librarySnapshots.delete(owner, library, saved.id());
    assertTrue(librarySnapshots.list(owner, library).isEmpty());
    assertEquals(single, snapshots.list(owner, first).getFirst());
  }

  @Test
  void changedInventoryAuthorizationOrPendingJobBlocksRestore() {
    fake();
    long first = indexed("企业章程"), second = indexed("会议记录");
    var saved = librarySnapshots.create(owner, library);
    var preview = librarySnapshots.preview(owner, library, saved.id());
    jobs.enqueue(owner, first, null);
    assertFalse(librarySnapshots.preview(owner, library, saved.id()).canRestore());
    assertStatus(409, () -> librarySnapshots.create(owner, library));
    assertStatus(409, () -> librarySnapshots.restore(owner, library, saved.id(), preview.token()));
    jdbc.update("UPDATE embedding_job SET state='CANCELLED' WHERE document_id=?", first);
    long newlyPublished = document(library, editor, "新资料.txt", "新资料", true);
    assertFalse(librarySnapshots.preview(owner, library, saved.id()).canRestore());
    assertStatus(409, () -> librarySnapshots.create(owner, library));
    jdbc.update("UPDATE knowledge_document SET status='DRAFT' WHERE id=?", newlyPublished);
    assertStatus(409, () -> librarySnapshots.restore(owner, library, saved.id(), preview.token()));
    governance.access(
        owner, second, true, List.of(editorId), governance.access(owner, second).version());
    assertStatus(404, () -> librarySnapshots.list(owner, library));
    assertStatus(404, () -> librarySnapshots.preview(owner, library, saved.id()));
    assertStatus(404, () -> librarySnapshots.restore(owner, library, saved.id(), preview.token()));
    assertStatus(404, () -> librarySnapshots.delete(owner, library, saved.id()));
  }

  @Test
  void archivedChangedBodyAndDamagedMemberAreIndependentlyBlocked() {
    fake();
    indexed("年度制度");
    long last = indexed("年度办法");
    var saved = librarySnapshots.create(owner, library);
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertTrue(librarySnapshots.preview(owner, library, saved.id()).blockers().contains("知识库当前只读"));
    jdbc.update("UPDATE knowledge_library SET state='ACTIVE' WHERE id=?", library);
    jdbc.update(
        "UPDATE knowledge_document SET content_revision=content_revision+1 WHERE id=?", last);
    assertTrue(
        librarySnapshots.preview(owner, library, saved.id()).blockers().stream()
            .anyMatch(x -> x.contains("正文版本")));
    jdbc.update(
        "UPDATE knowledge_document SET content_revision=content_revision-1 WHERE id=?", last);
    jdbc.update(
        "UPDATE embedding_snapshot_chunk SET start_offset=start_offset+1 WHERE document_id=?",
        last);
    var damaged = librarySnapshots.preview(owner, library, saved.id());
    assertFalse(damaged.canRestore());
    assertNull(damaged.token());
    assertStatus(409, () -> librarySnapshots.create(owner, library));
    jdbc.update("DELETE FROM embedding_index_snapshot WHERE document_id=?", last);
    assertFalse(librarySnapshots.list(owner, library).getFirst().complete());
    assertTrue(
        librarySnapshots.preview(owner, library, saved.id()).blockers().contains("快照成员已缺失或不完整"));
  }

  @Test
  void secondDocumentAuditFailureRollsBackSnapshotAndRestore() {
    fake();
    long first = indexed("制度甲"), second = indexed("制度乙");
    doThrow(new IllegalStateException("fixture audit unavailable"))
        .when(audit)
        .record(owner, "DOCUMENT_EMBEDDING_SNAPSHOT_CREATED", "DOCUMENT", second);
    assertThrows(IllegalStateException.class, () -> librarySnapshots.create(owner, library));
    assertTrue(librarySnapshots.list(owner, library).isEmpty());
    assertTrue(snapshots.list(owner, first).isEmpty());
    reset(audit);
    var saved = librarySnapshots.create(owner, library);
    retrieval.index(owner, first, null);
    retrieval.index(owner, second, null);
    var before = List.of(builds(first), builds(second));
    var preview = librarySnapshots.preview(owner, library, saved.id());
    doThrow(new IllegalStateException("fixture audit unavailable"))
        .when(audit)
        .record(owner, "DOCUMENT_EMBEDDING_SNAPSHOT_RESTORED", "DOCUMENT", second);
    assertThrows(
        IllegalStateException.class,
        () -> librarySnapshots.restore(owner, library, saved.id(), preview.token()));
    assertEquals(before, List.of(builds(first), builds(second)));
  }

  @Test
  void concurrentSqlReaderSeesBothPriorBuildsUntilCommit() throws Exception {
    fake();
    long first = indexed("规程甲"), second = indexed("规程乙");
    var saved = librarySnapshots.create(owner, library);
    retrieval.index(owner, first, null);
    retrieval.index(owner, second, null);
    var before = List.of(builds(first), builds(second));
    var preview = librarySnapshots.preview(owner, library, saved.id());
    try (var reader = Executors.newSingleThreadExecutor()) {
      doAnswer(
              call -> {
                var during = reader.submit(() -> List.of(builds(first), builds(second)));
                assertEquals(before, during.get(8, TimeUnit.SECONDS));
                return null;
              })
          .when(audit)
          .record(owner, "LIBRARY_EMBEDDING_SNAPSHOT_RESTORED", "LIBRARY", library);
      librarySnapshots.restore(owner, library, saved.id(), preview.token());
      assertNotEquals(before.getFirst(), builds(first));
      assertNotEquals(before.getLast(), builds(second));
    }
  }

  @Test
  void exposesOnlyAggregatesAndRequiresCsrfAndAdministrator() throws Exception {
    fake();
    indexed("合同样例");
    String path = "/api/admin/embedding-index/libraries/" + library + "/snapshots";
    var session = new MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, owner));
    mvc.perform(post(path).with(user(owner).roles("ADMIN")).session(session))
        .andExpect(status().isForbidden());
    mvc.perform(post(path).with(user(owner).roles("ADMIN")).with(csrf()).session(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.documents").value(1))
        .andExpect(jsonPath("$.inventoryHash").doesNotExist());
    mvc.perform(get(path).with(user(owner).roles("ADMIN")).session(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].complete").value(true))
        .andExpect(jsonPath("$[0].members").doesNotExist());
    var editorSession = new MockHttpSession();
    editorSession.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, editor));
    mvc.perform(get(path).with(user(editor).roles("MEMBER")).session(editorSession))
        .andExpect(status().isForbidden());
    String id = librarySnapshots.list(owner, library).getFirst().snapshot().id();
    mvc.perform(
            post(path + "/" + id + "/restore")
                .with(user(owner).roles("ADMIN"))
                .with(csrf())
                .session(session)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\":\"invalid\"}"))
        .andExpect(status().isBadRequest());
  }
}
