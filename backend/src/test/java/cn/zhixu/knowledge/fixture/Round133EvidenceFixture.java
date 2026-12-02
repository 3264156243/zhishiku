package cn.zhixu.knowledge.fixture;

import java.security.Principal;
import java.time.*;
import java.util.Map;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

/** Test-classpath-only application clock; never changes the OS clock or a persistent database. */
@Configuration
@Profile("round133-fixture")
public class Round133EvidenceFixture {
  public static class FixtureClock extends Clock {
    volatile Instant now = Instant.parse("2030-11-01T12:00:00Z");

    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    public Clock withZone(ZoneId zone) {
      return Clock.fixed(now, zone);
    }

    public Instant instant() {
      return now;
    }
  }

  @Bean
  @Primary
  FixtureClock round133Clock() {
    return new FixtureClock();
  }

  @RestController
  @Profile("round133-fixture")
  public static class Controller {
    final JdbcTemplate jdbc;
    final FixtureClock clock;

    public Controller(JdbcTemplate jdbc, FixtureClock clock) {
      this.jdbc = jdbc;
      this.clock = clock;
    }

    void guard(Principal actor) throws Exception {
      try (var c = jdbc.getDataSource().getConnection()) {
        if (actor == null
            || !actor.getName().equals("round133_admin")
            || !c.getMetaData().getURL().split(";", 2)[0].equals("jdbc:h2:mem:round133"))
          throw new IllegalStateException("Disposable round133 fixture required");
      }
    }

    public record Time(Instant now) {}

    @PostMapping("/api/admin/round133/clock")
    public Object time(Principal actor, @RequestBody Time time) throws Exception {
      guard(actor);
      if (time.now() == null
          || time.now().isBefore(Instant.parse("2030-01-01T00:00:00Z"))
          || time.now().isAfter(Instant.parse("2031-01-01T00:00:00Z")))
        throw new IllegalArgumentException("Synthetic acceptance year only");
      clock.now = time.now();
      return Map.of("asOf", clock.instant());
    }

    @GetMapping("/api/admin/round133/receipts")
    public Object receipts(Principal actor) throws Exception {
      guard(actor);
      return Map.of(
          "asOf",
          clock.instant(),
          "schema",
          jdbc.queryForObject(
              "SELECT MAX(CAST(version AS INTEGER)) FROM flyway_schema_history WHERE success=TRUE",
              Integer.class),
          "items",
          jdbc.queryForList(
              "SELECT document_id,user_id,stage,expires_at,delivered_at FROM"
                  + " governance_notice_delivery ORDER BY id"),
          "cursor",
          jdbc.queryForMap(
              "SELECT last_library_id,version FROM governance_delivery_cursor WHERE id=1"));
    }
  }
}
