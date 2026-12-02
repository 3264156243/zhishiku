package cn.zhixu.knowledge.fixture;

import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import cn.zhixu.knowledge.search.RerankProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.Principal;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

/** Offline protocol fixture. Does not evaluate embedding quality or contact a provider. */
@Configuration
@Profile("round136-fixture")
public class Round136MetricsFixture {
  public static class Gate extends SiliconFlowEmbedding {
    volatile boolean unavailable;
    final AtomicInteger calls = new AtomicInteger();

    public Gate(ObjectMapper mapper) {
      super(mapper, 1, "", "offline-fixture", "", 0, 0);
    }

    @Override
    public List<float[]> embed(List<String> texts) {
      if (unavailable) throw new Unavailable();
      calls.incrementAndGet();
      return texts.stream()
          .map(
              text -> {
                float[] v = new float[1024];
                v[text.contains("空结果") ? 2 : text.contains("差旅") || text.contains("出差") ? 0 : 1] =
                    1;
                return v;
              })
          .toList();
    }
  }

  @Bean
  @Primary
  Gate round136Gate(ObjectMapper mapper) {
    return new Gate(mapper);
  }

  public static class Ranker implements RerankProvider {
    volatile String mode = "reverse";
    final AtomicInteger calls = new AtomicInteger();

    public String identity() {
      return "offline-contract-reranker-v1";
    }

    public Set<Long> approvedLibraries() {
      return Set.of(1L);
    }

    public Response score(Request request) {
      calls.incrementAndGet();
      if (mode.equals("unavailable")) throw new IllegalStateException("Offline failure injection");
      var rows = new ArrayList<Rank>();
      for (int n = 0; n < request.documents().size(); n++)
        rows.add(new Rank(mode.equals("invalid") ? 0 : n, (double) n));
      return new Response(request.identity(), request.candidateFingerprint(), rows);
    }
  }

  @Bean
  Ranker round136Ranker() {
    return new Ranker();
  }

  @RestController
  @Profile("round136-fixture")
  public static class Controller {
    final JdbcTemplate jdbc;
    final Gate gate;
    final Ranker ranker;

    public Controller(JdbcTemplate jdbc, Gate gate, Ranker ranker) {
      this.jdbc = jdbc;
      this.gate = gate;
      this.ranker = ranker;
    }

    void guard(Principal actor) throws Exception {
      try (var c = jdbc.getDataSource().getConnection()) {
        if (actor == null
            || !actor.getName().equals("round136_admin")
            || !c.getMetaData().getURL().split(";", 2)[0].equals("jdbc:h2:mem:round136"))
          throw new IllegalStateException("Disposable round136 fixture required");
      }
    }

    public record Change(boolean unavailable) {}

    @PostMapping("/api/admin/round136/vector-state")
    public Object change(Principal actor, @RequestBody Change value) throws Exception {
      guard(actor);
      gate.unavailable = value.unavailable();
      return state(actor);
    }

    @GetMapping("/api/admin/round136/vector-state")
    public Object state(Principal actor) throws Exception {
      guard(actor);
      return Map.of(
          "calls", gate.calls.get(), "unavailable", gate.unavailable, "externalModelCalls", 0);
    }

    public record RankingChange(String mode) {}

    @PostMapping("/api/admin/round136/rerank-state")
    public Object ranking(Principal actor, @RequestBody RankingChange value) throws Exception {
      guard(actor);
      if (!Set.of("reverse", "invalid", "unavailable").contains(value.mode()))
        throw new IllegalArgumentException("Unsupported fixture mode");
      ranker.mode = value.mode();
      return Map.of("mode", ranker.mode, "calls", ranker.calls.get(), "externalModelCalls", 0);
    }
  }
}
