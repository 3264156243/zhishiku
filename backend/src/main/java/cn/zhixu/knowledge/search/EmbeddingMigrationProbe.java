package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Checks a model contract with synthetic data between two short database transactions. */
@Service
public class EmbeddingMigrationProbe {
  private final EmbeddingMigrationService migrations;
  private final SiliconFlowEmbedding embedding;

  public EmbeddingMigrationProbe(
      EmbeddingMigrationService migrations, SiliconFlowEmbedding embedding) {
    this.migrations = migrations;
    this.embedding = embedding;
  }

  @Transactional(propagation = Propagation.NEVER)
  public EmbeddingMigrationService.Probe check(String actor, long library, long targetVersion) {
    var plan = migrations.prepareProbe(actor, library, targetVersion);
    boolean passed;
    try {
      embedding.probe(plan.target().profile());
      passed = true;
    } catch (SiliconFlowEmbedding.Unavailable failure) {
      passed = false;
    }
    return migrations.finishProbe(plan, passed);
  }
}
