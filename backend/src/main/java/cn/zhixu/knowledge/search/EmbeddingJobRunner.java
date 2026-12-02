package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.common.ApiException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(
    name = "knowledge.tasks.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class EmbeddingJobRunner {
  private final EmbeddingJobService jobs;
  private final HybridAnswerRetrieval retrieval;

  public EmbeddingJobRunner(EmbeddingJobService jobs, HybridAnswerRetrieval retrieval) {
    this.jobs = jobs;
    this.retrieval = retrieval;
  }

  @Scheduled(fixedDelayString = "${knowledge.embedding.poll-interval-ms:2000}")
  public void process() {
    var lease = jobs.claim();
    if (lease == null) return;
    try {
      while (true) {
        int offset = jobs.progress(lease);
        if (offset < 0) return;
        if (offset == lease.plan().passages().size()) {
          jobs.publishStaged(lease);
          return;
        }
        int count =
            Math.min(
                cn.zhixu.knowledge.model.SiliconFlowEmbedding.MAX_BATCH,
                lease.plan().passages().size() - offset);
        if (!jobs.stage(lease, offset, retrieval.executeBatch(lease.plan(), offset, count))) return;
      }
    } catch (ApiException failure) {
      jobs.fail(lease, failure.status == 502);
    } catch (RuntimeException failure) {
      jobs.fail(lease, true);
    }
  }
}
