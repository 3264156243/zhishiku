package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.search.EmbeddingJobRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Representative parser payloads and synthetic vectors; this is not a model-quality test. */
class SpreadsheetIndexConsistencyTest extends EmbeddingSnapshotTest {
  @Autowired ContentRepository repository;
  @Autowired ObjectMapper json;

  private String row(String amount) {
    return "A4=2026 | B4=Q1 | C4="
        + amount
        + "万元〔上方C3=收入（万元）；合并A1:D1=销售统计〕 | D4=12.5%〔"
        + "原表说明".repeat(80)
        + "〕";
  }

  private String locations(String text) throws Exception {
    return json.writeValueAsString(
        List.of(
            Map.of(
                "text", text, "label", "销售表!A4:D4", "sheet", "销售表", "cell", "A4:D4", "page", 2)));
  }

  private long source() throws Exception {
    fake();
    String text = row("12,500.50");
    long id = document(library, editor, "结构化派生样本-" + UUID.randomUUID() + ".txt", text, false);
    repository.parsed(id, text, locations(text), "[]");
    long version = content.read(editor, id).version();
    content.transition(editor, id, version, "submit");
    content.transition(owner, id, version + 1, "approve");
    return id;
  }

  @Test
  void publishedVectorsRetainWorksheetCoordinatesAndExactSourceSlices() throws Exception {
    long id = source();
    var plan = retrieval.prepareBuild(owner, id, null);
    assertTrue(plan.passages().size() > 1);
    retrieval.index(owner, id, null);
    var state = retrieval.documentIndex(owner, id);
    assertEquals(plan.passages().size(), state.indexedChunks());
    assertEquals("headings-paragraphs-cells-v3", state.publication().chunking().algorithm());
    var document = content.read(owner, id);
    for (var capture : plan.passages()) {
      assertEquals("销售表", capture.location().sheet());
      assertEquals("A4:D4", capture.location().cell());
      assertEquals(2, capture.location().page());
      assertTrue(locator.matches(document, capture.location(), capture.quote()));
    }
    assertTrue(plan.passages().stream().anyMatch(p -> p.quote().contains("C4=12,500.50万元")));
  }

  @Test
  void newParserRevisionFencesOldWorkerAndOldCitation() throws Exception {
    long id = source();
    retrieval.index(owner, id, null);
    var original = content.read(owner, id);
    var capture = locator.capture(original, "收入");
    jobs.enqueue(owner, id, null);
    var lease = jobs.claim();
    assertNotNull(lease);
    var returned = retrieval.executeBuild(lease.plan());
    String replacement = row("13,000.75");
    long revision =
        revisions.create(
            editor,
            id,
            original.version(),
            "修订派生样本.txt",
            replacement.getBytes(StandardCharsets.UTF_8),
            "合成结构化修订");
    jdbc.update(
        "UPDATE document_revision SET locations_json=? WHERE document_id=? AND revision_number=?",
        locations(replacement),
        id,
        revision);
    revisions.transition(editor, id, revision, revisionVersion(id, revision), "submit");
    revisions.transition(owner, id, revision, revisionVersion(id, revision), "approve");
    assertEquals(409, assertThrows(ApiException.class, () -> jobs.succeed(lease, returned)).status);
    var current = content.read(owner, id);
    assertEquals(original.contentRevision() + 1, current.contentRevision());
    assertFalse(locator.matches(current, capture.location(), capture.quote()));
    assertTrue(locator.matches(original, capture.location(), capture.quote()));
    retrieval.index(owner, id, null);
    var next = retrieval.documentIndex(owner, id);
    assertEquals(current.contentRevision(), next.indexedRevision());
    assertEquals(current.contentRevision(), next.publication().contentRevision());
    assertTrue(
        retrieval.prepareBuild(owner, id, null).passages().stream()
            .anyMatch(p -> p.quote().contains("13,000.75万元")));
  }

  @Test
  void failedWorksheetRebuildKeepsWholePriorIndexAndCanRetry() throws Exception {
    long id = source();
    retrieval.index(owner, id, null);
    var before = retrieval.documentIndex(owner, id);
    doThrow(new cn.zhixu.knowledge.model.SiliconFlowEmbedding.Unavailable())
        .when(embeddings)
        .embed(anyList());
    jobs.enqueue(owner, id, null);
    new EmbeddingJobRunner(jobs, retrieval).process();
    assertEquals(before, retrieval.documentIndex(owner, id));
    var failed =
        jobs.list(owner, library).stream()
            .filter(job -> job.documentId() == id)
            .findFirst()
            .orElseThrow();
    assertEquals("RETRY_WAIT", failed.state());
    fake();
    jdbc.update(
        "UPDATE embedding_job SET next_attempt_at='2000-01-01 00:00:00' WHERE document_id=?", id);
    new EmbeddingJobRunner(jobs, retrieval).process();
    var after = retrieval.documentIndex(owner, id);
    assertNotEquals(before.buildId(), after.buildId());
    assertEquals(before.indexedChunks(), after.indexedChunks());
    assertEquals(
        1L,
        retrieval.publications(owner, id, null).items().stream()
            .filter(item -> item.current())
            .count());
  }
}
