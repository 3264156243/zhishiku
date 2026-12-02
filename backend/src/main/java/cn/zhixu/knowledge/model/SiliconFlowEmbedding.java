package cn.zhixu.knowledge.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class SiliconFlowEmbedding {
  public static final String MODEL = "BAAI/bge-m3";
  public static final int DIMENSIONS = 1024;
  public static final String PROVIDER = "siliconflow";
  public static final EmbeddingProfile PROFILE = new EmbeddingProfile(PROVIDER, MODEL, DIMENSIONS);
  public static final int MAX_BATCH = 32;
  private static final int MAX_TRIAL_LIBRARIES = 4;
  private static final int TIMEOUT_SECONDS = 8;
  private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
  private static final List<String> PROBE_INPUT =
      List.of("知识库模型接口核验样本。", "Document indexing compatibility fixture.");
  private final URI endpoint = URI.create("https://api.siliconflow.cn/v1/embeddings");
  private final HttpClient client =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(3))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();
  private final Semaphore inFlight = new Semaphore(2);
  private final ObjectMapper mapper;
  private final List<Long> libraries;
  private final String key;
  private final EmbeddingProfile migrationProbeProfile;
  private final long migrationBuildLibrary;

  public SiliconFlowEmbedding(
      ObjectMapper mapper,
      @Value("${knowledge.embedding.test-library-id:0}") long legacyLibrary,
      @Value("${knowledge.embedding.test-library-ids:}") String libraryIds,
      @Value("${knowledge.embedding.api-key:}") String key,
      @Value("${knowledge.embedding.migration-probe-model:}") String probeModel,
      @Value("${knowledge.embedding.migration-probe-dimensions:0}") int probeDimensions,
      @Value("${knowledge.embedding.migration-build-library-id:0}") long migrationBuildLibrary) {
    this.libraries = configuredLibraries(legacyLibrary, libraryIds);
    if (!libraries.isEmpty() && !key.matches("[\\x21-\\x7e]{1,512}"))
      throw new IllegalArgumentException("Invalid embedding configuration");
    this.mapper = mapper;
    this.key = key;
    this.migrationProbeProfile =
        probeModel.isBlank() && probeDimensions == 0
            ? null
            : new EmbeddingProfile(PROVIDER, probeModel, probeDimensions);
    if (migrationBuildLibrary != 0
        && (!libraries.contains(migrationBuildLibrary)
            || migrationProbeProfile == null
            || PROFILE.equals(migrationProbeProfile)))
      throw new IllegalArgumentException("Invalid embedding migration build approval");
    this.migrationBuildLibrary = migrationBuildLibrary;
  }

  private static List<Long> configuredLibraries(long legacyLibrary, String libraryIds) {
    if (legacyLibrary < 0 || (legacyLibrary != 0 && !libraryIds.isBlank()))
      throw new IllegalArgumentException("Use one embedding library configuration");
    if (libraryIds.isBlank()) return legacyLibrary == 0 ? List.of() : List.of(legacyLibrary);
    var values = libraryIds.split(",", -1);
    if (values.length > MAX_TRIAL_LIBRARIES)
      throw new IllegalArgumentException("Too many embedding trial libraries");
    List<Long> ids;
    try {
      ids = Arrays.stream(values).map(String::strip).map(Long::valueOf).toList();
    } catch (NumberFormatException malformed) {
      throw new IllegalArgumentException("Invalid embedding trial library IDs");
    }
    if (ids.stream().anyMatch(id -> id < 1) || ids.stream().distinct().count() != ids.size())
      throw new IllegalArgumentException("Invalid embedding trial library IDs");
    return ids;
  }

  public List<Long> libraries() {
    return libraries;
  }

  public List<float[]> embed(List<String> texts) {
    return request(PROFILE, texts);
  }

  public boolean supportsProbe(EmbeddingProfile profile) {
    return !libraries.isEmpty()
        && (PROFILE.equals(profile) || profile.equals(migrationProbeProfile));
  }

  /** Runs only deployment-approved profiles, against the existing trusted provider endpoint. */
  public void probe(EmbeddingProfile profile) {
    if (!supportsProbe(profile)) throw new Unavailable();
    request(profile, PROBE_INPUT);
  }

  public boolean approvesCandidate(long library, EmbeddingProfile profile) {
    return PROFILE.equals(profile)
        || (migrationBuildLibrary != 0
            && migrationBuildLibrary == library
            && migrationProbeProfile.equals(profile));
  }

  public static int candidateBatchSize(EmbeddingProfile profile) {
    // Preserve the existing upper bound on the total number of response values.
    return Math.min(MAX_BATCH, MAX_BATCH * DIMENSIONS / profile.dimensions());
  }

  public List<float[]> embedCandidate(long library, EmbeddingProfile profile, List<String> texts) {
    if (!approvesCandidate(library, profile) || texts.size() > candidateBatchSize(profile))
      throw new Unavailable();
    return PROFILE.equals(profile) ? embed(texts) : request(profile, texts);
  }

  private List<float[]> request(EmbeddingProfile profile, List<String> texts) {
    if (libraries.isEmpty()
        || texts.isEmpty()
        || texts.size() > MAX_BATCH
        || texts.stream()
            .anyMatch(text -> text.isBlank() || text.codePointCount(0, text.length()) > 256)
        || !inFlight.tryAcquire()) throw new Unavailable();
    try {
      var body = mapper.writeValueAsBytes(Map.of("model", profile.model(), "input", texts));
      var request =
          HttpRequest.newBuilder(endpoint)
              .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
              .header("Authorization", "Bearer " + key)
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofByteArray(body))
              .build();
      var future = client.sendAsync(request, ignored -> new LimitedBody());
      try {
        var response =
            cn.zhixu.knowledge.conversation.GenerationControl.await(future, TIMEOUT_SECONDS);
        if (response.statusCode() != 200) throw new Unavailable();
        return decode(profile, mapper.readTree(response.body()), texts.size());
      } catch (TimeoutException failure) {
        future.cancel(true);
        throw new Unavailable();
      } catch (InterruptedException failure) {
        future.cancel(true);
        Thread.currentThread().interrupt();
        throw new Unavailable();
      }
    } catch (ExecutionException | IOException failure) {
      throw new Unavailable();
    } finally {
      inFlight.release();
    }
  }

  static List<float[]> decode(JsonNode root, int count) {
    return decode(PROFILE, root, count);
  }

  static List<float[]> decode(EmbeddingProfile profile, JsonNode root, int count) {
    if (root == null || !profile.model().equals(root.path("model").asText()))
      throw new Unavailable();
    var data = root.path("data");
    if (!data.isArray() || data.size() != count) throw new Unavailable();
    float[][] result = new float[count][];
    for (var row : data) {
      var index = row.path("index");
      var values = row.path("embedding");
      if (!index.isIntegralNumber()
          || !index.canConvertToInt()
          || index.intValue() < 0
          || index.intValue() >= count
          || result[index.intValue()] != null
          || !values.isArray()
          || values.size() != profile.dimensions()) throw new Unavailable();
      var vector = new float[profile.dimensions()];
      for (int i = 0; i < profile.dimensions(); i++) {
        var value = values.get(i);
        if (!value.isNumber() || !Float.isFinite(value.floatValue())) throw new Unavailable();
        vector[i] = value.floatValue();
      }
      try {
        result[index.intValue()] = EmbeddingVectors.normalize(profile, vector);
      } catch (IllegalArgumentException invalid) {
        throw new Unavailable();
      }
    }
    return Arrays.asList(result);
  }

  public static final class Unavailable extends RuntimeException {}

  private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
    private final HttpResponse.BodySubscriber<byte[]> delegate =
        HttpResponse.BodySubscribers.ofByteArray();
    private Flow.Subscription subscription;
    private long received;

    @Override
    public CompletionStage<byte[]> getBody() {
      return delegate.getBody();
    }

    @Override
    public void onSubscribe(Flow.Subscription value) {
      subscription = value;
      delegate.onSubscribe(value);
    }

    @Override
    public void onNext(List<ByteBuffer> buffers) {
      for (var buffer : buffers) received += buffer.remaining();
      if (received > MAX_RESPONSE_BYTES) {
        subscription.cancel();
        delegate.onError(new IOException("Embedding response byte limit exceeded"));
      } else delegate.onNext(buffers);
    }

    @Override
    public void onError(Throwable failure) {
      delegate.onError(failure);
    }

    @Override
    public void onComplete() {
      delegate.onComplete();
    }
  }
}
