package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(
    name = "knowledge.tasks.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class EmbeddingTargetRunner {
  private final EmbeddingTargetJobs jobs;
  private final SiliconFlowEmbedding embedding;

  public EmbeddingTargetRunner(EmbeddingTargetJobs jobs, SiliconFlowEmbedding embedding) {
    this.jobs = jobs;
    this.embedding = embedding;
  }

  @Scheduled(fixedDelayString = "${knowledge.embedding.poll-interval-ms:2000}")
  public void process() {
    var lease = jobs.claim();
    if (lease == null) return;
    try {
      var batch = jobs.batch(lease);
      if (batch == null || batch.texts().isEmpty()) return;
      var vectors = embedding.embedCandidate(batch.library(), batch.profile(), batch.texts());
      jobs.complete(lease, vectors);
    } catch (ApiException invalid) {
      jobs.fail(lease, false);
    } catch (RuntimeException unavailable) {
      jobs.fail(lease, true);
    }
  }
}
