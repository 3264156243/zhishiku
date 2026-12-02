package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.conversation.CitationLocator;
import cn.zhixu.knowledge.search.EmbeddingJobRunner;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

@AutoConfigureMockMvc
class EmbeddingPublicationTest extends EmbeddingStructureTest {
  @Autowired MockMvc mvc;

  private long published() {
    fake();
    return document(library, editor, "发布记录.txt", "差旅制度：凭发票报销。" + java.util.UUID.randomUUID(), true);
  }

  private org.springframework.mock.web.MockHttpSession session(String actor) {
    var value = new org.springframework.mock.web.MockHttpSession();
    value.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, actor));
    return value;
  }

  @Test
  void syncAndWorkerPublishActualMetadataAndOnlyOneCurrentGeneration() {
    long target = published();
    retrieval.index(owner, target, null);
    var original = retrieval.documentIndex(owner, target);
    var metadata = original.publication();
    assertNotNull(metadata);
    assertEquals(original.buildId(), metadata.buildId());
    assertEquals(original.contentRevision(), metadata.contentRevision());
    assertEquals(original.documentVersion(), metadata.documentVersion());
    assertEquals("BAAI/bge-m3", metadata.model());
    assertEquals(1024, metadata.dimensions());
    assertEquals(original.indexedChunks(), metadata.indexedChunks());
    assertEquals(locator.partitionPolicy(), metadata.chunking());
    assertNotNull(metadata.publishedAt());
    assertTrue(metadata.current());
    assertEquals(Boolean.TRUE, original.chunkingMatchesCurrent());
    jobs.enqueue(owner, target, null);
    new EmbeddingJobRunner(jobs, retrieval).process();
    var history = retrieval.publications(owner, target, null);
    assertEquals(2, history.items().size());
    assertTrue(history.items().getFirst().current());
    assertFalse(history.items().getLast().current());
    assertEquals(metadata.buildId(), history.items().getLast().buildId());
    assertNull(history.nextBefore());
  }

  @Test
  void changedDeploymentPolicyDoesNotRewritePublishedMetadataOrDisableItsIndex() {
    long target = published();
    retrieval.index(owner, target, null);
    var original = retrieval.documentIndex(owner, target);
    doReturn(new CitationLocator.PartitionPolicy("future-test-version", 64, 32))
        .when(locator)
        .partitionPolicy();
    var current = retrieval.documentIndex(owner, target);
    assertEquals(original.publication(), current.publication());
    assertEquals(Boolean.FALSE, current.chunkingMatchesCurrent());
    assertEquals("READY", current.state());
  }

  @Test
  void legacyUnknownPolicyIsNeverInferredFromCurrentConfiguration() {
    long target = published();
    retrieval.index(owner, target, null);
    jdbc.update("DELETE FROM embedding_index_publication WHERE document_id=?", target);
    var current = retrieval.documentIndex(owner, target);
    assertEquals("READY", current.state());
    assertNotNull(current.buildId());
    assertNull(current.publication());
    assertNull(current.chunkingMatchesCurrent());
    assertTrue(retrieval.publications(owner, target, null).items().isEmpty());
  }

  @Test
  void failedAuditRollsBackBothPublicationAndNewVectors() {
    long target = published();
    retrieval.index(owner, target, null);
    var original = retrieval.documentIndex(owner, target);
    doThrow(new IllegalStateException("fixture audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("DOCUMENT_EMBEDDING_INDEXED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> retrieval.index(owner, target, null));
    assertEquals(original, retrieval.documentIndex(owner, target));
    assertEquals(1, retrieval.publications(owner, target, null).items().size());
  }

  @Test
  void removalKeepsOnlyHistoricalMetadataAndRebuildGetsNewCurrentPublication() {
    long target = published();
    retrieval.index(owner, target, null);
    retrieval.remove(owner, target, change(retrieval.documentIndex(owner, target)));
    var removed = retrieval.documentIndex(owner, target);
    assertNull(removed.publication());
    assertEquals("MISSING", removed.state());
    assertFalse(retrieval.publications(owner, target, null).items().getFirst().current());
    retrieval.index(owner, target, null);
    assertEquals(2, retrieval.publications(owner, target, null).items().size());
    assertTrue(retrieval.documentIndex(owner, target).publication().current());
  }

  @Test
  void cursorPagesAreBoundedStableAndScopedToTheRequestedDocument() {
    long target = published(), other = published();
    for (int i = 0; i < 22; i++) retrieval.index(owner, target, null);
    retrieval.index(owner, other, null);
    var first = retrieval.publications(owner, target, null);
    assertEquals(20, first.items().size());
    assertNotNull(first.nextBefore());
    retrieval.index(owner, target, null);
    var older = retrieval.publications(owner, target, first.nextBefore());
    assertEquals(2, older.items().size());
    assertNull(older.nextBefore());
    assertTrue(older.items().stream().noneMatch(row -> row.current()));
    assertTrue(older.items().stream().allMatch(row -> row.id() < first.nextBefore()));
    assertEquals(
        400,
        assertThrows(ApiException.class, () -> retrieval.publications(owner, target, 0L)).status);
  }

  @Test
  void historyEndpointRequiresCurrentAdminReadAccessAndHidesRevokedDocuments() throws Exception {
    long target = published();
    retrieval.index(owner, target, null);
    String path = "/api/admin/embedding-index/documents/" + target + "/publications";
    mvc.perform(get(path).with(user(owner)).session(session(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].model").value("BAAI/bge-m3"))
        .andExpect(jsonPath("$.items[0].current").value(true))
        .andExpect(jsonPath("$.items[0].content").doesNotExist())
        .andExpect(jsonPath("$.items[0].embedding").doesNotExist());
    mvc.perform(get(path).with(user(editor)).session(session(editor)))
        .andExpect(status().isForbidden());
    mvc.perform(get(path + "?before=0").with(user(owner)).session(session(owner)))
        .andExpect(status().isBadRequest());
    governance.access(
        owner, target, true, List.of(editorId), governance.access(owner, target).version());
    mvc.perform(get(path).with(user(owner)).session(session(owner)))
        .andExpect(status().isNotFound());
  }
}
