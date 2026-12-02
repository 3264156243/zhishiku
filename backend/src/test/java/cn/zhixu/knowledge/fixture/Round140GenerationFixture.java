package cn.zhixu.knowledge.fixture;

import cn.zhixu.knowledge.conversation.AnswerModel;
import cn.zhixu.knowledge.conversation.GenerationControl;
import cn.zhixu.knowledge.conversation.MockAnswerModel;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Disposable protocol/clock fixture. It does not exist on the production classpath. */
@Configuration
@Profile("round140-fixture")
public class Round140GenerationFixture {
  public static final class FixtureClock extends Clock {
    private final AtomicLong offsetSeconds = new AtomicLong();

    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    public Clock withZone(ZoneId zone) {
      return Clock.offset(Clock.system(zone), Duration.ofSeconds(offsetSeconds.get()));
    }

    public Instant instant() {
      return Instant.now().plusSeconds(offsetSeconds.get());
    }

    long advance(long seconds) {
      return offsetSeconds.addAndGet(seconds);
    }
  }

  static void database(JdbcTemplate jdbc) {
    try (var connection = jdbc.getDataSource().getConnection()) {
      if (!connection.getMetaData().getURL().split(";", 2)[0].equals("jdbc:h2:mem:round140"))
        throw new IllegalStateException("Disposable round140 database required");
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException(failure);
    }
  }

  @Bean
  @Primary
  FixtureClock round140Clock() {
    return new FixtureClock();
  }

  @Bean
  @Primary
  AnswerModel round140Model(JdbcTemplate jdbc, ObjectMapper mapper, MockAnswerModel fallback) {
    database(jdbc);
    var http =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    return new AnswerModel() {
      public String engine() {
        return "controlled-http-generation-r140";
      }

      public String answer() {
        throw new Failure(null);
      }

      public AnswerModel forLibrary(long library) {
        return library == 1 ? this : fallback;
      }

      public Result complete(String requestId, Request input) {
        database(jdbc);
        if (input.evidence().isEmpty()) throw new Failure(null);
        try {
          var body =
              mapper.writeValueAsString(
                  Map.of(
                      "requestId",
                      requestId,
                      "question",
                      input.question(),
                      "evidenceCount",
                      input.evidence().size(),
                      "streaming",
                      cn.zhixu.knowledge.conversation.GenerationDelivery.streaming()));
          var request =
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:18109/answer"))
                  .header("Content-Type", "application/json")
                  .timeout(Duration.ofSeconds(90))
                  .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                  .build();
          var response =
              GenerationControl.await(
                  http.sendAsync(
                      request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)),
                  90);
          if (response.statusCode() != 200) throw new Failure(null);
          var result = mapper.readTree(response.body());
          var usage =
              new Usage(
                  result.path("inputTokens").longValue(),
                  result.path("outputTokens").longValue(),
                  result.path("receipt").asText());
          if (!result.path("answer").isTextual() || result.path("answer").asText().isBlank())
            throw new Failure(usage);
          return new Result(result.path("answer").asText(), usage, List.of(1));
        } catch (GenerationControl.Stopped stopped) {
          throw stopped;
        } catch (AnswerModel.Failure failure) {
          throw failure;
        } catch (java.util.concurrent.TimeoutException failure) {
          throw new TimedOut();
        } catch (InterruptedException failure) {
          Thread.currentThread().interrupt();
          throw new Failure(null);
        } catch (Exception failure) {
          throw new Failure(null);
        }
      }
    };
  }

  @RestController
  @Profile("round140-fixture")
  public static class Controller {
    private final JdbcTemplate jdbc;
    private final FixtureClock clock;

    public Controller(JdbcTemplate jdbc, FixtureClock clock) {
      this.jdbc = jdbc;
      this.clock = clock;
    }

    void guard(Principal actor) {
      database(jdbc);
      if (actor == null || !actor.getName().equals("round140_admin"))
        throw new IllegalStateException("Named disposable administrator required");
    }

    @GetMapping("/api/admin/round140/baseline")
    public Object baseline(Principal actor) {
      guard(actor);
      return Map.of(
          "schema",
          jdbc.queryForObject(
              "SELECT MAX(CAST(version AS INTEGER)) FROM flyway_schema_history WHERE success=TRUE",
              Integer.class),
          "libraries",
          jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_library", Long.class),
          "conversations",
          jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_conversation", Long.class),
          "modelCalls",
          jdbc.queryForObject("SELECT COUNT(*) FROM model_call", Long.class),
          "asOf",
          clock.instant());
    }

    public record Advance(long seconds) {}

    @PostMapping("/api/admin/round140/advance")
    public Object advance(Principal actor, @RequestBody Advance request) {
      guard(actor);
      if (request.seconds() < 1 || request.seconds() > 61)
        throw new IllegalArgumentException("Only bounded acceptance-clock advances allowed");
      long offset = clock.advance(request.seconds());
      return Map.of("asOf", clock.instant(), "advancedSeconds", offset);
    }

    @GetMapping("/api/admin/round140/diagnostics")
    public Object diagnostics(Principal actor) {
      guard(actor);
      return Map.of(
          "asOf",
          clock.instant(),
          "calls",
          jdbc.queryForList(
              "SELECT"
                  + " request_id,conversation_id,request_key,engine_id,simulated,state,input_tokens,output_tokens,provider_request_id"
                  + " FROM model_call ORDER BY created_at,id"),
          "attempts",
          jdbc.queryForList(
              "SELECT"
                  + " conversation_id,request_key,state,started_at,deadline_at,finished_at,turn_id,reason"
                  + " FROM conversation_generation ORDER BY id"),
          "turns",
          jdbc.queryForList(
              "SELECT id,conversation_id,request_key,answer FROM conversation_turn ORDER BY id"));
    }
  }
}
