package cn.zhixu.knowledge.conversation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

@Component
@Primary
@ConditionalOnProperty(name = "knowledge.answer.provider", havingValue = "chat")
public class OpenAiCompatibleAnswerModel implements AnswerModel {
  private static final int MAX_RESPONSE_BYTES = 512 * 1024;
  private static final int MAX_PROMPT_BYTES = 512 * 1024;
  private static final int MAX_ANSWER_LENGTH = 12_000;

  private static final HttpClient CLIENT =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(5))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();
  private static final Semaphore IN_FLIGHT = new Semaphore(2);
  private final MockAnswerModel fallback;
  private final ObjectMapper mapper;
  private final URI endpoint;
  private final String model;
  private final String key;
  private final long library;
  private final int maxOutputTokens;
  private final int timeoutSeconds;

  public OpenAiCompatibleAnswerModel(
      MockAnswerModel fallback,
      ObjectMapper mapper,
      @Value("${knowledge.answer.base-url:}") String baseUrl,
      @Value("${knowledge.answer.model:}") String model,
      @Value("${knowledge.answer.api-key:}") String key,
      @Value("${knowledge.answer.library-id:0}") long library,
      @Value("${knowledge.answer.max-output-tokens:512}") int maxOutputTokens,
      @Value("${knowledge.answer.timeout-seconds:25}") int timeoutSeconds) {
    if (library < 1
        || !model.matches("[A-Za-z0-9][A-Za-z0-9./:_-]{0,39}")
        || !key.matches("[\\x21-\\x7e]{1,512}")
        || maxOutputTokens < 64
        || maxOutputTokens > 2048
        || timeoutSeconds < 5
        || timeoutSeconds > 45)
      throw new IllegalArgumentException("Invalid answer provider configuration");
    final URI base;
    try {
      base = URI.create(baseUrl);
    } catch (IllegalArgumentException invalid) {
      throw new IllegalArgumentException("Invalid HTTPS answer provider endpoint");
    }
    if (!"https".equals(base.getScheme())
        || base.getHost() == null
        || base.getRawUserInfo() != null
        || base.getRawQuery() != null
        || base.getRawFragment() != null)
      throw new IllegalArgumentException("Invalid HTTPS answer provider endpoint");
    this.endpoint = URI.create(base.toString().replaceFirst("/+$", "") + "/chat/completions");
    this.fallback = fallback;
    this.mapper = mapper;
    this.model = model;
    this.key = key;
    this.library = library;
    this.maxOutputTokens = maxOutputTokens;
    this.timeoutSeconds = timeoutSeconds;
  }

  @Override
  public AnswerModel forLibrary(long libraryId) {
    return libraryId == library ? this : fallback;
  }

  @Override
  public String engine() {
    return model;
  }

  @Override
  public String answer() {
    throw new Failure(null);
  }

  @Override
  public Result complete(String requestId, Request input) {
    if (GroundedAnswer.GENERAL_SOURCE.equals(input.promptSource())) {
      if (!input.evidence().isEmpty()) throw new Failure(null);
      try {
        var raw = invoke(requestId, GroundedAnswer.GENERAL_POLICY,
            mapper.writeValueAsString(Map.of("question", input.question())),
            input.temperature(), maxOutputTokens, timeoutSeconds, GenerationDelivery.streaming());
        return GroundedAnswer.decode(mapper, raw, 0);
      } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
        throw new Failure(null);
      }
    }
    if (!("PUBLISHED".equals(input.promptSource()) || "BUILTIN".equals(input.promptSource()))
        || input.evidence().isEmpty()
        || input.businessPrompt().isBlank()) throw new Failure(null);
    var raw =
        invoke(
            requestId,
            GroundedAnswer.POLICY
                + (input.directEvidenceRequired() ? GroundedAnswer.DIRECT_EVIDENCE_POLICY : ""),
            "管理员表达说明：\n" + input.systemPrompt() + "\n\n本轮问题与授权摘录：\n" + input.businessPrompt(),
            input.temperature(),
            maxOutputTokens, timeoutSeconds, GenerationDelivery.streaming());
    return GroundedAnswer.decode(mapper, raw, input.evidence().size());
  }

  public void testConnection() {
    invoke(
        java.util.UUID.randomUUID().toString(),
        "Reply briefly.",
        "This is a synthetic connection test. Reply with OK.",
        java.math.BigDecimal.ZERO,
        128, timeoutSeconds, false);
  }

  @Override
  public boolean supportsQueryRewrite() {
    return true;
  }

  @Override
  public boolean sameProvider(AnswerModel other) {
    return other instanceof OpenAiCompatibleAnswerModel selected
        && endpoint.equals(selected.endpoint)
        && model.equals(selected.model)
        && key.equals(selected.key)
        && library == selected.library
        && maxOutputTokens == selected.maxOutputTokens
        && timeoutSeconds == selected.timeoutSeconds;
  }

  @Override
  public Planned planQuestion(String requestId, String question, List<String> priorQuestions) {
    try {
      String prompt = mapper.writeValueAsString(Map.of(
          "priorQuestions", priorQuestions, "question", question));
      var raw = invoke(requestId, QueryRewrite.POLICY, prompt, java.math.BigDecimal.ZERO, 384,
          Math.min(8, timeoutSeconds), false);
      return QueryRewrite.decode(mapper, raw);
    } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
      throw new Failure(null);
    }
  }

  private Result invoke(
      String requestId,
      String system,
      String prompt,
      java.math.BigDecimal temperature,
      int outputTokens,
      int requestTimeout,
      boolean streaming) {
    if (!IN_FLIGHT.tryAcquire()) throw new Failure(null);
    try {
      var parameters =
          new java.util.HashMap<String, Object>(
              Map.of(
                  "model",
                  model,
                  "temperature",
                  temperature,
                  "max_completion_tokens",
                  outputTokens,
                  "messages",
                  List.of(
                      Map.of("role", "system", "content", system),
                      Map.of("role", "user", "content", prompt))));
      if (streaming) {
        parameters.put("stream", true);
        parameters.put("stream_options", Map.of("include_usage", true));
      }
      var body = mapper.writeValueAsBytes(parameters);
      if (body.length > MAX_PROMPT_BYTES) throw new Failure(null);
      var request =
          HttpRequest.newBuilder(endpoint)
              .timeout(Duration.ofSeconds(requestTimeout))
              .header("Authorization", "Bearer " + key)
              .header("Content-Type", "application/json")
              .header("Accept", streaming ? "text/event-stream" : "application/json")
              .header("X-Client-Request-Id", requestId)
              .POST(HttpRequest.BodyPublishers.ofByteArray(body))
              .build();
      GenerationControl.check();
      var future = CLIENT.sendAsync(request, ignored -> new BoundedBody());
      HttpResponse<byte[]> response;
      try {
        response = GenerationControl.await(future, requestTimeout);
      } catch (TimeoutException failure) {
        future.cancel(true);
        throw new TimedOut();
      } catch (InterruptedException failure) {
        future.cancel(true);
        Thread.currentThread().interrupt();
        throw new Failure(null);
      }
      if (response.statusCode() != 200) throw new Failure(null);
      if (streaming) {
        if (!response
            .headers()
            .firstValue("Content-Type")
            .orElse("")
            .toLowerCase(java.util.Locale.ROOT)
            .startsWith("text/event-stream")) throw new Failure(null);
        return parseStream(mapper, response.body(), model);
      }
      return parse(mapper.readTree(response.body()), model);
    } catch (ExecutionException failure) {
      if (failure.getCause() instanceof java.net.http.HttpTimeoutException) throw new TimedOut();
      throw new Failure(null);
    } catch (IOException | IllegalArgumentException failure) {
      throw new Failure(null);
    } finally {
      IN_FLIGHT.release();
    }
  }

  static Result parse(JsonNode root, String model) {
    if (root == null || !root.isObject()) throw new Failure(null);
    var usage = usage(root);
    var choice = root.path("choices").path(0);
    var answer = choice.path("message").path("content");
    if (!model.equals(root.path("model").asText())
        || !"stop".equals(choice.path("finish_reason").asText())
        || !answer.isTextual()
        || answer.textValue().isBlank()
        || answer.textValue().length() > MAX_ANSWER_LENGTH) throw new Failure(usage);
    return new Result(answer.textValue(), usage);
  }

  /**
   * Buffers a bounded provider SSE response; raw deltas never bypass grounded-answer validation.
   */
  static Result parseStream(ObjectMapper mapper, byte[] bytes, String model) {
    Usage receipt = null;
    try {
      if (bytes.length > MAX_RESPONSE_BYTES) throw new Failure(null);
      String text =
          java.nio.charset.StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes))
              .toString()
              .replace("\r\n", "\n")
              .replace('\r', '\n');
      if (!text.endsWith("\n\n")) throw new Failure(null);
      StringBuilder answer = new StringBuilder();
      String id = null;
      boolean stopped = false, done = false;
      for (String frame : text.split("\n\n", -1)) {
        if (frame.isBlank()) continue;
        if (frame.length() > 65536) throw new Failure(receipt);
        StringBuilder data = new StringBuilder();
        for (String line : frame.split("\n", -1)) {
          if (line.startsWith("data:")) {
            if (!data.isEmpty()) data.append('\n');
            String value = line.substring(5);
            data.append(value.startsWith(" ") ? value.substring(1) : value);
          } else if (!(line.isEmpty()
              || line.startsWith(":")
              || line.startsWith("event:")
              || line.startsWith("id:")
              || line.startsWith("retry:"))) throw new Failure(receipt);
        }
        if (data.isEmpty()) continue;
        if (done) throw new Failure(receipt);
        if (data.toString().equals("[DONE]")) {
          done = true;
          continue;
        }
        var chunk = mapper.readTree(data.toString());
        if (!chunk.isObject()
            || !model.equals(chunk.path("model").asText())
            || !chunk.path("id").isTextual()) throw new Failure(receipt);
        String currentId = chunk.path("id").textValue();
        if (id == null) id = currentId;
        if (!id.equals(currentId)) throw new Failure(receipt);
        var actual = usage(chunk);
        if (actual != null) {
          if (receipt != null) throw new Failure(receipt);
          receipt = actual;
        }
        var choices = chunk.path("choices");
        if (!choices.isArray() || choices.size() > 1) throw new Failure(receipt);
        if (choices.isEmpty()) continue;
        if (stopped) throw new Failure(receipt);
        var choice = choices.get(0);
        if (!choice.path("index").isIntegralNumber() || choice.path("index").intValue() != 0)
          throw new Failure(receipt);
        var delta = choice.path("delta");
        if (!delta.isObject()
            || (delta.hasNonNull("role") && !delta.path("role").asText().equals("assistant"))
            || delta.hasNonNull("refusal")
            || delta.hasNonNull("tool_calls")
            || delta.hasNonNull("function_call")) throw new Failure(receipt);
        if (delta.hasNonNull("content")) {
          if (!delta.get("content").isTextual()) throw new Failure(receipt);
          answer.append(delta.get("content").textValue());
          if (answer.length() > MAX_ANSWER_LENGTH) throw new Failure(receipt);
        }
        if (choice.hasNonNull("finish_reason")) {
          if (!"stop".equals(choice.get("finish_reason").asText())) throw new Failure(receipt);
          stopped = true;
        }
      }
      if (!done || !stopped || answer.isEmpty()) throw new Failure(receipt);
      return new Result(answer.toString(), receipt);
    } catch (Failure failure) {
      throw failure;
    } catch (IOException | RuntimeException malformed) {
      throw new Failure(receipt);
    }
  }

  private static Usage usage(JsonNode root) {
    var usage = root.path("usage");
    var input = usage.path("prompt_tokens");
    var output = usage.path("completion_tokens");
    var id = root.path("id");
    if (!input.isIntegralNumber()
        || !input.canConvertToLong()
        || !output.isIntegralNumber()
        || !output.canConvertToLong()
        || !id.isTextual()) return null;
    try {
      return new Usage(input.longValue(), output.longValue(), id.textValue());
    } catch (IllegalArgumentException malformed) {
      return null;
    }
  }

  private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
    private final HttpResponse.BodySubscriber<byte[]> bytes =
        HttpResponse.BodySubscribers.ofByteArray();
    private Flow.Subscription subscription;
    private long received;

    @Override
    public CompletionStage<byte[]> getBody() {
      return bytes.getBody();
    }

    @Override
    public void onSubscribe(Flow.Subscription value) {
      subscription = value;
      bytes.onSubscribe(value);
    }

    @Override
    public void onNext(List<ByteBuffer> buffers) {
      for (var buffer : buffers) received += buffer.remaining();
      if (received > MAX_RESPONSE_BYTES) {
        subscription.cancel();
        bytes.onError(new IOException("Provider response exceeded the byte limit"));
      } else bytes.onNext(buffers);
    }

    @Override
    public void onError(Throwable failure) {
      bytes.onError(failure);
    }

    @Override
    public void onComplete() {
      bytes.onComplete();
    }
  }
}
