package cn.zhixu.knowledge.content;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(
    name = {"knowledge.tasks.enabled", "knowledge.purge.cleanup-enabled"},
    havingValue = "true",
    matchIfMissing = true)
public class PurgeCleanupRunner {
  private final PurgeObjectCleanup cleanup;

  public PurgeCleanupRunner(PurgeObjectCleanup cleanup) {
    this.cleanup = cleanup;
  }

  @Bean(name = "purgeCleanupScheduler", defaultCandidate = false)
  static ThreadPoolTaskScheduler scheduler() {
    var scheduler = new ThreadPoolTaskScheduler();
    scheduler.setThreadNamePrefix("purge-cleanup-");
    return scheduler;
  }

  @Scheduled(fixedDelay = 5000, scheduler = "purgeCleanupScheduler")
  void run() {
    cleanup.next(null, false);
  }
}
