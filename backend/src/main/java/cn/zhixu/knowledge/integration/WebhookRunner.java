package cn.zhixu.knowledge.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "knowledge.webhook.enabled", havingValue = "true")
public class WebhookRunner {
  private record Event(
      int schemaVersion, String eventId, String type, String occurredAt, long libraryId) {}

  private final WebhookService deliveries;
  private final WebhookTransport transport;
  private final ObjectMapper mapper;
  private final Clock clock;

  public WebhookRunner(
      WebhookService deliveries, WebhookTransport transport, ObjectMapper mapper, Clock clock) {
    this.deliveries = deliveries;
    this.transport = transport;
    this.mapper = mapper;
    this.clock = clock;
  }

  @Bean(name = "webhookScheduler", defaultCandidate = false)
  static ThreadPoolTaskScheduler webhookScheduler() {
    var scheduler = new ThreadPoolTaskScheduler();
    scheduler.setThreadNamePrefix("webhook-");
    return scheduler;
  }

  @Scheduled(fixedDelay = 1000, scheduler = "webhookScheduler")
  void process() throws JsonProcessingException {
    var lease = deliveries.claim();
    if (lease == null) return;
    var event = lease.event();
    var body =
        mapper.writeValueAsBytes(
            new Event(
                1,
                event.eventId(),
                event.type(),
                event.occurredAt().toString(),
                lease.libraryId()));
    if (!deliveries.admit(lease)) return;
    deliveries.complete(lease, transport.post(clock.instant().getEpochSecond(), body));
  }
}
