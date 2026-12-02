package cn.zhixu.knowledge.fixture;

import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.Principal;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

/** Test-only availability injection around the real approved adapter. No endpoint/key override. */
@Configuration
@Profile("round135-fixture")
public class Round135VectorFixture {
  public static class Gate extends SiliconFlowEmbedding {
    final SiliconFlowEmbedding delegate;
    volatile boolean unavailable;
    final AtomicInteger realRequests = new AtomicInteger();

    public Gate(ObjectMapper mapper, SiliconFlowEmbedding delegate) {
      super(mapper, 0, "", "", "", 0, 0);
      this.delegate = delegate;
    }

    @Override
    public List<Long> libraries() {
      return delegate.libraries();
    }

    @Override
    public List<float[]> embed(List<String> texts) {
      if (unavailable) throw new Unavailable();
      realRequests.incrementAndGet();
      return delegate.embed(texts);
    }
  }

  @Bean
  @Primary
  Gate round135Gate(
      ObjectMapper mapper, @Qualifier("siliconFlowEmbedding") SiliconFlowEmbedding delegate) {
    return new Gate(mapper, delegate);
  }

  @RestController
  @Profile("round135-fixture")
  public static class Controller {
    final JdbcTemplate jdbc;
    final Gate gate;

    public Controller(JdbcTemplate jdbc, Gate gate) {
      this.jdbc = jdbc;
      this.gate = gate;
    }

    void guard(Principal actor) throws Exception {
      try (var c = jdbc.getDataSource().getConnection()) {
        if (actor == null
            || !actor.getName().equals("round135_admin")
            || !c.getMetaData().getURL().split(";", 2)[0].equals("jdbc:h2:mem:round135"))
          throw new IllegalStateException("Disposable round135 fixture required");
      }
    }

    public record Change(boolean unavailable) {}

    @PostMapping("/api/admin/round135/vector-state")
    public Object change(Principal actor, @RequestBody Change change) throws Exception {
      guard(actor);
      gate.unavailable = change.unavailable();
      return status(actor);
    }

    @GetMapping("/api/admin/round135/vector-state")
    public Object status(Principal actor) throws Exception {
      guard(actor);
      return Map.of(
          "unavailable",
          gate.unavailable,
          "realRequests",
          gate.realRequests.get(),
          "model",
          SiliconFlowEmbedding.MODEL);
    }
  }
}
