package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.conversation.CitationLocator;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

class EmbeddingStructureTest extends EmbeddingBatchTest {
  @MockitoSpyBean CitationLocator locator;

  @Test
  void headingsPublishAsSeparateMappedChunksAndStatusReportsEffectivePolicy() {
    fake();
    long target = document(library, editor, "标题切分.md", "# 第一章\n差旅办法\n## 凭证要求\n差旅发票", true);
    var plan = retrieval.prepareBuild(owner, target, null);
    assertEquals(2, plan.passages().size());
    assertEquals(locator.partitionPolicy(), plan.chunking());
    assertEquals(plan.chunking(), retrieval.status(owner).chunking());
    jobs.enqueue(owner, target, null);
    new cn.zhixu.knowledge.search.EmbeddingJobRunner(jobs, retrieval).process();
    assertEquals(2, retrieval.documentIndex(owner, target).indexedChunks());
    var source = content.read(owner, target);
    for (var capture : plan.passages())
      assertTrue(locator.matches(source, capture.location(), capture.quote()));
  }

  @Test
  void changedPolicyFencesOldLeaseEvenWhenThePassageTextIsIdentical() {
    fake();
    long target = document(library, editor, "短文.txt", "差旅发票", true);
    jobs.enqueue(owner, target, null);
    var old = jobs.claim();
    assertTrue(jobs.stage(old, 0, retrieval.executeBuild(old.plan())));
    doReturn(new CitationLocator.PartitionPolicy("future-test-version", 240, 100))
        .when(locator)
        .partitionPolicy();
    assertEquals(409, assertThrows(ApiException.class, () -> jobs.progress(old)).status);
    jdbc.update(
        "UPDATE embedding_job SET lease_until='2000-01-01 00:00:00' WHERE document_id=?", target);
    var replacement = jobs.claim();
    assertEquals(old.plan().passages(), replacement.plan().passages());
    assertNotEquals(old.plan().chunking(), replacement.plan().chunking());
    assertEquals(0, jobs.progress(replacement));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_job_stage WHERE document_id=?", Integer.class, target));
    assertEquals(-1, jobs.progress(old));
  }

  @Test
  void excessiveHeadingCountIsRejectedBeforeEmbeddingCalls() {
    fake();
    long target = document(library, editor, "大量章节.md", "# 差旅章节\n正文\n".repeat(513), true);
    clearInvocations(embeddings);
    assertEquals(
        409, assertThrows(ApiException.class, () -> jobs.enqueue(owner, target, null)).status);
    verify(embeddings, never()).embed(org.mockito.ArgumentMatchers.anyList());
  }
}
