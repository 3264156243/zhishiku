package cn.zhixu.knowledge.processing;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(
    name = "knowledge.tasks.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class UploadMaintenance {
  private final UploadService uploads;

  public UploadMaintenance(UploadService uploads) {
    this.uploads = uploads;
  }

  @Scheduled(fixedDelay = 60000)
  public void clean() {
    for (String id : uploads.pendingCleanup()) uploads.expire(id);
  }
}
