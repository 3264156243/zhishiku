package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import cn.zhixu.knowledge.search.EmbeddingJobRunner;
import cn.zhixu.knowledge.search.EmbeddingJobService;
import cn.zhixu.knowledge.search.HybridAnswerRetrieval;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.Principal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import javax.net.ssl.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.annotation.*;

/** Real HTTP/browser acceptance with a local TLS model contract fixture; no external models. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT,
    properties = {
      "spring.config.import=optional:file:../.local/e2e.properties",
      "server.address=127.0.0.1",
      "server.port=8081",
      "knowledge.embedding.test-library-id=${INDEX_ACCEPTANCE_LIBRARY:0}",
      "knowledge.embedding.api-key=isolated-fixture-only",
      "knowledge.embedding.migration-probe-model=example/embedding-next",
      "knowledge.embedding.migration-probe-dimensions=1536",
      "knowledge.embedding.migration-build-library-id=${INDEX_MIGRATION_BUILD_LIBRARY:0}",
      "knowledge.answer.provider=mock",
      "knowledge.answer.management-enabled=false",
      "knowledge.tasks.enabled=false",
      "knowledge.purge.cleanup-enabled=false"
    })
@Import(EmbeddingIndexAcceptanceTest.FixtureConfiguration.class)
@EnabledIfEnvironmentVariable(named = "INDEX_ACCEPTANCE_CASE", matches = "[123]")
class EmbeddingIndexAcceptanceTest {
  @Autowired SiliconFlowEmbedding embeddings;
  @Autowired EmbeddingJobService jobs;
  @Autowired cn.zhixu.knowledge.search.EmbeddingTargetJobs targetJobs;
  @Autowired HybridAnswerRetrieval retrieval;
  @Autowired LocalModel model;

  @Test
  void executesOneOriginalCaseThroughRealHttpAndBrowser() throws Exception {
    var root = Path.of("..").toAbsolutePath().normalize();
    int number = Integer.parseInt(System.getenv("INDEX_ACCEPTANCE_CASE"));
    var originalEndpoint = ReflectionTestUtils.getField(embeddings, "endpoint");
    var originalClient = ReflectionTestUtils.getField(embeddings, "client");
    ReflectionTestUtils.setField(
        embeddings, "endpoint", URI.create("https://127.0.0.1:8849/v1/embeddings"));
    ReflectionTestUtils.setField(
        embeddings,
        "client",
        HttpClient.newBuilder()
            .sslContext(model.ssl)
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build());
    var runner = new EmbeddingJobRunner(jobs, retrieval);
    var worker = Executors.newSingleThreadScheduledExecutor();
    var workerErrors = new CopyOnWriteArrayList<String>();
    worker.scheduleWithFixedDelay(
        () -> {
          try {
            runner.process();
            new cn.zhixu.knowledge.search.EmbeddingTargetRunner(targetJobs, embeddings).process();
          } catch (RuntimeException failure) {
            workerErrors.add(failure.getClass().getSimpleName());
          }
        },
        0,
        200,
        TimeUnit.MILLISECONDS);
    Process browser = null;
    try {
      var log = root.resolve(".local/round83-case" + number + "-browser.log");
      browser =
          new ProcessBuilder(
                  "node", root.resolve("tools/embedding-index-acceptance-e2e.cjs").toString())
              .directory(root.toFile())
              .redirectErrorStream(true)
              .redirectOutput(log.toFile())
              .start();
      assertTrue(
          browser.waitFor(120, TimeUnit.SECONDS),
          "Browser acceptance timeout; inspect private log");
      assertEquals(0, browser.exitValue(), "Browser case failed; inspect private log");
      assertTrue(workerErrors.isEmpty(), "Unexpected queue worker error");
      assertTrue(model.indexCalls > 0 && model.queryCalls > 0);
    } finally {
      model.release();
      if (browser != null && browser.isAlive()) browser.destroyForcibly();
      worker.shutdownNow();
      assertTrue(worker.awaitTermination(12, TimeUnit.SECONDS));
      ReflectionTestUtils.setField(embeddings, "endpoint", originalEndpoint);
      ReflectionTestUtils.setField(embeddings, "client", originalClient);
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class FixtureConfiguration {
    @Bean(destroyMethod = "close")
    LocalModel localModel(ObjectMapper mapper) throws Exception {
      return new LocalModel(mapper);
    }

    @Bean
    FixtureController embeddingFixtureController(
        LocalModel model, JdbcTemplate jdbc, AccountService accounts, ContentRepository content)
        throws Exception {
      try (var connection = jdbc.getDataSource().getConnection()) {
        assertTrue(
            connection
                .getMetaData()
                .getURL()
                .matches("jdbc:mysql://127\\.0\\.0\\.1:3306/zhixu_security_test(?:\\?.*)?"));
      }
      return new FixtureController(model, jdbc, accounts, content);
    }
  }

  @TestComponent
  @RestController
  @RequestMapping("/api/admin/_embedding-fixture")
  static class FixtureController {
    private static String vectorHash(byte[] bytes) {
      try {
        return java.util.HexFormat.of()
            .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
      } catch (java.security.NoSuchAlgorithmException impossible) {
        throw new IllegalStateException(impossible);
      }
    }

    private final LocalModel model;
    private final JdbcTemplate jdbc;
    private final AccountService accounts;
    private final ContentRepository content;

    FixtureController(
        LocalModel model, JdbcTemplate jdbc, AccountService accounts, ContentRepository content) {
      this.model = model;
      this.jdbc = jdbc;
      this.accounts = accounts;
      this.content = content;
    }

    record Control(String mode) {}

    @PostMapping("/control")
    Map<String, Object> control(Principal actor, @RequestBody Control control) {
      accounts.requireAdmin(actor.getName());
      synchronized (model) {
        switch (control.mode()) {
          case "fail-second-batch" -> {
            model.failAt = model.indexCalls + 2;
            model.generation = 1;
          }
          case "hold-second-batch" -> {
            model.holdAt = model.indexCalls + 2;
            model.generation = 1;
            model.gate = new CountDownLatch(1);
          }
          case "release" -> model.release();
          case "hold-next-batch" -> {
            model.holdAt = model.indexCalls + 1;
            model.gate = new CountDownLatch(1);
          }
          case "probe-wrong-dimension" -> model.wrongProbeDimension = true;
          case "probe-correct" -> model.wrongProbeDimension = false;
          case "alternate-fail-second" -> model.failAlternateAt = model.alternateCalls + 2;
          default -> throw new IllegalArgumentException("Unsupported isolated fixture mode");
        }
      }
      return state(actor);
    }

    @GetMapping("/state")
    Map<String, Object> state(Principal actor) {
      accounts.requireAdmin(actor.getName());
      return Map.of(
          "schemaVersion",
          jdbc.queryForObject("SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1", String.class),
          "indexCalls",
          model.indexCalls,
          "queryCalls",
          model.queryCalls,
          "probeCalls",
          model.probeCalls,
          "alternateCalls",
          model.alternateCalls,
          "alternateBatchSizes",
          List.copyOf(model.alternateBatchSizes),
          "holding",
          model.holding,
          "failedCalls",
          model.failedCalls,
          "batchSizes",
          List.copyOf(model.batchSizes));
    }

    @GetMapping("/snapshot/{id}")
    Map<String, Object> snapshot(Principal actor, @PathVariable long id) {
      accounts.requireAdmin(actor.getName());
      content.requireReadable(id, accounts.require(actor.getName()).id());
      // One SQL statement: each observation gets one committed MVCC snapshot.
      var rows =
          jdbc.query(
              "SELECT"
                  + " chunk_number,build_id,content_revision,segment_index,start_offset,end_offset,embedding"
                  + " FROM document_embedding_chunk WHERE document_id=? ORDER BY chunk_number",
              (r, i) ->
                  Map.of(
                      "number",
                      r.getInt(1),
                      "buildId",
                      r.getString(2),
                      "revision",
                      r.getLong(3),
                      "segment",
                      r.getInt(4),
                      "start",
                      r.getInt(5),
                      "end",
                      r.getInt(6),
                      "bytes",
                      r.getBytes(7).length,
                      "sha256",
                      vectorHash(r.getBytes(7)),
                      "axis",
                      java.nio.ByteBuffer.wrap(r.getBytes(7)).getFloat()),
              id);
      int stages =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM embedding_job_stage WHERE document_id=?", Integer.class, id);
      return Map.of(
          "rows",
          rows,
          "staged",
          stages,
          "model",
          SiliconFlowEmbedding.MODEL,
          "dimensions",
          SiliconFlowEmbedding.DIMENSIONS);
    }
  }

  static final class LocalModel implements AutoCloseable {
    final SSLContext ssl;
    final HttpsServer server;
    final ExecutorService requests = Executors.newCachedThreadPool();
    final List<Integer> batchSizes = new CopyOnWriteArrayList<>();
    final List<Integer> alternateBatchSizes = new CopyOnWriteArrayList<>();
    volatile int indexCalls, queryCalls, probeCalls, failAt, holdAt, generation, failedCalls;
    volatile int alternateCalls, failAlternateAt;
    volatile boolean holding, blocked, wrongProbeDimension;
    volatile CountDownLatch gate = new CountDownLatch(0);

    LocalModel(ObjectMapper mapper) throws Exception {
      var store = KeyStore.getInstance("PKCS12");
      try (var input = Files.newInputStream(Path.of(System.getenv("INDEX_ACCEPTANCE_PFX")))) {
        store.load(input, "fixture-only".toCharArray());
      }
      var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      keys.init(store, "fixture-only".toCharArray());
      var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      trust.init(store);
      ssl = SSLContext.getInstance("TLS");
      ssl.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
      server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 8849), 0);
      server.setHttpsConfigurator(new HttpsConfigurator(ssl));
      server.setExecutor(requests);
      server.createContext(
          "/v1/embeddings",
          exchange -> {
            try (exchange) {
              if (!exchange.getRequestMethod().equals("POST")
                  || !"Bearer isolated-fixture-only"
                      .equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(403, -1);
                return;
              }
              var input = mapper.readTree(exchange.getRequestBody());
              if ("example/embedding-next".equals(input.path("model").asText())) {
                var texts = input.path("input");
                boolean probe =
                    texts.equals(
                        mapper.valueToTree(
                            List.of("知识库模型接口核验样本。", "Document indexing compatibility fixture.")));
                if (!probe
                    && (!texts.isArray()
                        || texts.isEmpty()
                        || texts.size() > 21
                        || System.getenv("INDEX_MIGRATION_BUILD_LIBRARY") == null)) {
                  exchange.sendResponseHeaders(400, -1);
                  return;
                }
                int call = 0;
                synchronized (this) {
                  if (probe) probeCalls++;
                  else {
                    call = ++alternateCalls;
                    alternateBatchSizes.add(texts.size());
                  }
                }
                if (!probe && call == failAlternateAt) {
                  exchange.sendResponseHeaders(503, -1);
                  return;
                }
                var vector = new float[probe && wrongProbeDimension ? 1024 : 1536];
                vector[0] = 1;
                var data = new ArrayList<Map<String, Object>>();
                for (int i = texts.size() - 1; i >= 0; i--)
                  data.add(Map.of("index", i, "embedding", vector));
                byte[] response =
                    mapper.writeValueAsBytes(
                        Map.of("model", "example/embedding-next", "data", data));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                return;
              }
              if (!SiliconFlowEmbedding.MODEL.equals(input.path("model").asText())
                  || !input.path("input").isArray()) {
                exchange.sendResponseHeaders(400, -1);
                return;
              }
              var texts = input.get("input");
              boolean query = texts.size() == 1 && texts.get(0).asText().equals("出差报销需要哪种票据？");
              int call;
              synchronized (this) {
                if (query) {
                  queryCalls++;
                  call = 0;
                } else {
                  call = ++indexCalls;
                  batchSizes.add(texts.size());
                }
                if (!query && call == failAt) blocked = true;
              }
              if (!query && blocked) {
                failedCalls++;
                exchange.sendResponseHeaders(503, -1);
                return;
              }
              if (!query && call == holdAt) {
                holding = true;
                try {
                  gate.await(7, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                } finally {
                  holding = false;
                }
              }
              var data = new ArrayList<Map<String, Object>>();
              for (int i = 0; i < texts.size(); i++) {
                var vector = new float[SiliconFlowEmbedding.DIMENSIONS];
                int axis = query || texts.get(i).asText().contains("电子住宿发票") ? 0 : 1;
                vector[axis] = query || generation == 0 ? 1 : .8f;
                if (!query && generation != 0) vector[2] = .6f;
                data.add(Map.of("index", i, "embedding", vector));
              }
              byte[] response =
                  mapper.writeValueAsBytes(
                      Map.of("model", SiliconFlowEmbedding.MODEL, "data", data));
              exchange.getResponseHeaders().set("Content-Type", "application/json");
              exchange.sendResponseHeaders(200, response.length);
              exchange.getResponseBody().write(response);
            }
          });
      server.start();
    }

    synchronized void release() {
      blocked = false;
      failAt = 0;
      holdAt = 0;
      gate.countDown();
    }

    @Override
    public void close() {
      release();
      server.stop(0);
      requests.shutdownNow();
    }
  }
}
