package cn.zhixu.knowledge.notification;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(
    name = {"knowledge.tasks.enabled", "knowledge.governance.delivery-enabled"},
    havingValue = "true",
    matchIfMissing = true)
public class GovernanceDeliveryRunner {
  private final GovernanceDeliveryService service;
  private final int libraries, documents;

  public GovernanceDeliveryRunner(
      GovernanceDeliveryService service,
      @Value("${knowledge.governance.delivery-library-batch:20}") int libraries,
      @Value("${knowledge.governance.delivery-document-batch:200}") int documents) {
    if (libraries < 1 || libraries > 100 || documents < 1 || documents > 500)
      throw new IllegalArgumentException("Invalid governance delivery batch configuration");
    this.service = service;
    this.libraries = libraries;
    this.documents = documents;
  }

  @Bean(name = "governanceDeliveryScheduler", defaultCandidate = false)
  static ThreadPoolTaskScheduler scheduler() {
    var scheduler = new ThreadPoolTaskScheduler();
    scheduler.setThreadNamePrefix("governance-delivery-");
    return scheduler;
  }

  @Scheduled(
      fixedDelayString = "${knowledge.governance.delivery-interval-ms:60000}",
      initialDelayString = "${knowledge.governance.delivery-initial-delay-ms:10000}",
      scheduler = "governanceDeliveryScheduler")
  public void process() {
    var cursor = service.cursor();
    var batch = service.nextLibraries(cursor, libraries);
    if (batch.isEmpty()) {
      if (cursor.lastLibraryId() != 0) service.advance(cursor, 0);
      return;
    }
    for (long library : batch) {
      try {
        service.deliver(library, documents);
      } catch (RuntimeException failure) {
        LoggerFactory.getLogger(getClass())
            .warn("Governance delivery deferred for library {}", library);
        return;
      }
      if (!service.advance(cursor, library)) return;
      cursor = new GovernanceDeliveryService.Cursor(library, cursor.version() + 1);
    }
  }
}
