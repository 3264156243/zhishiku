package cn.zhixu.knowledge.processing;

import cn.zhixu.knowledge.common.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ParserClient {
  public record Segment(
      String label, String text, Integer page, String sheet, String cell, Double confidence) {}

  @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
  public record PageResult(int page, String state, String code) {}

  @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
  public record Result(List<Segment> segments, List<String> warnings, List<PageResult> pages) {
    public Result(List<Segment> segments, List<String> warnings) {
      this(segments, warnings, null);
    }

    public boolean partial() {
      return pages != null && pages.stream().anyMatch(p -> "FAILED".equals(p.state()));
    }
  }

  @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
  public record Preview(String image, String html, int pages, String title) {}

  public static class Failure extends RuntimeException {
    public final String code;
    public final boolean retryable;

    public Failure(String code, String message, boolean retryable) {
      super(message);
      this.code = code;
      this.retryable = retryable;
    }
  }

  private final HttpClient client =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .connectTimeout(Duration.ofSeconds(3))
          .build();
  private final ObjectMapper mapper;
  private final String address;
  private final String token;

  public ParserClient(
      ObjectMapper mapper,
      @Value("${knowledge.parser.base-url:http://127.0.0.1:8088}") String address,
      @Value("${knowledge.parser.token:}") String token) {
    this.mapper = mapper;
    this.address = address;
    this.token = token;
  }

  public boolean configured() {
    return !token.isBlank();
  }

  public Map<String, Object> capabilities() {
    if (!configured()) return Map.of("connected", false, "ocrAvailable", false);
    try {
      var request =
          HttpRequest.newBuilder(URI.create(address + "/health"))
              .header("Authorization", "Bearer " + token)
              .timeout(Duration.ofSeconds(3))
              .GET()
              .build();
      var response = client.send(request, info -> new LimitedBodySubscriber());
      if (response.statusCode() != 200) return Map.of("connected", false, "ocrAvailable", false);
      return Map.of(
          "connected",
          true,
          "ocrAvailable",
          mapper.readTree(response.body()).path("ocrAvailable").asBoolean());
    } catch (Exception exception) {
      return Map.of("connected", false, "ocrAvailable", false);
    }
  }

  public Result parse(Path file, String format, BooleanSupplier active) {
    try {
      var request =
          HttpRequest.newBuilder(URI.create(address + "/parse"))
              .header("Authorization", "Bearer " + token)
              .header("X-Document-Format", format)
              .header("Content-Type", "application/octet-stream")
              .timeout(Duration.ofSeconds(110))
              .POST(HttpRequest.BodyPublishers.ofFile(file))
              .build();
      var future = client.sendAsync(request, info -> new LimitedBodySubscriber());
      try {
        HttpResponse<String> response;
        while (true) {
          if (!active.getAsBoolean()) throw new Failure("CANCELLED", "任务已取消或权限已变化", false);
          try {
            response = future.get(500, TimeUnit.MILLISECONDS);
            break;
          } catch (TimeoutException waiting) {
            /* Check the durable lease while processing continues. */
          }
        }
        if (response.statusCode() != 200) {
          if (response.statusCode() >= 500 || response.statusCode() == 429)
            throw new Failure("SERVICE_UNAVAILABLE", "文档处理服务暂不可用，将按策略重试", true);
          String code = mapper.readTree(response.body()).path("code").asText("INVALID_DOCUMENT");
          throw new Failure(
              code.matches("[A-Z_]{1,40}") ? code : "INVALID_DOCUMENT", errorMessage(code), false);
        }
        if (response.body().length() > 8_000_000)
          throw new Failure("INVALID_RESPONSE", "解析结果超出允许范围", false);
        Result result = mapper.readValue(response.body(), Result.class);
        validate(result, format);
        return result;
      } finally {
        if (!future.isDone()) future.cancel(true);
      }
    } catch (Failure failure) {
      throw failure;
    } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
      throw new Failure("INVALID_RESPONSE", "文档处理服务返回的结构无效", false);
    } catch (java.util.concurrent.ExecutionException exception) {
      if (exception.getCause() instanceof Failure failure) throw failure;
      throw new Failure("SERVICE_UNAVAILABLE", "文档处理服务连接失败，将按策略重试", true);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new Failure("CANCELLED", "任务处理已中断", false);
    } catch (Exception exception) {
      throw new Failure("SERVICE_UNAVAILABLE", "文档处理服务连接失败，将按策略重试", true);
    }
  }

  public Preview preview(InputStream source, String format, int page) {
    if (!configured()) throw new ApiException(503, "原件预览服务暂不可用");
    try {
      var request =
          HttpRequest.newBuilder(URI.create(address + "/preview?page=" + page))
              .header("Authorization", "Bearer " + token)
              .header("X-Document-Format", format)
              .header("Content-Type", "application/octet-stream")
              .timeout(Duration.ofSeconds(27))
              .POST(HttpRequest.BodyPublishers.ofInputStream(() -> source))
              .build();
      var response = client.sendAsync(request, info -> new LimitedBodySubscriber());
      try {
        var reply = response.get(28, TimeUnit.SECONDS);
        if (reply.statusCode() == 422) {
          String code = mapper.readTree(reply.body()).path("code").asText();
          throw switch (code) {
            case "PREVIEW_PAGE" -> new ApiException(400, "预览页不存在");
            case "PROCESSING_TIMEOUT" -> new ApiException(504, "生成原件预览超时，请稍后重试");
            default -> new ApiException(422, "暂无法生成此文件的在线预览");
          };
        }
        if (reply.statusCode() != 200) throw new ApiException(503, "原件预览服务暂不可用");
        var preview = mapper.readValue(reply.body(), Preview.class);
        boolean visual = List.of("pdf", "png", "jpg").contains(format);
        if (preview.pages() < page
            || preview.pages() > 2000
            || (visual
                ? preview.image() == null || preview.html() != null
                : preview.html() == null || preview.image() != null))
          throw new ApiException(503, "原件预览暂不可用");
        return preview;
      } finally {
        if (!response.isDone()) response.cancel(true);
      }
    } catch (ApiException failure) {
      throw failure;
    } catch (TimeoutException failure) {
      throw new ApiException(504, "生成原件预览超时，请稍后重试");
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new ApiException(503, "原件预览已中断");
    } catch (Exception failure) {
      throw new ApiException(503, "原件预览暂不可用");
    }
  }

  public static void validate(Result result, String format) {
    boolean allowNoText =
        "png".equals(format)
            || "jpg".equals(format)
            || ("pdf".equals(format)
                && result != null
                && result.pages() != null
                && !result.pages().isEmpty());
    if (result == null
        || result.segments() == null
        || (!allowNoText && result.segments().isEmpty())
        || result.segments().size() > 20000
        || result.warnings() == null
        || result.warnings().size() > 20)
      throw new Failure("INVALID_RESPONSE", "文档处理服务返回的结构无效", false);
    long characters = 0;
    for (var segment : result.segments()) {
      if (segment == null
          || segment.label() == null
          || segment.label().length() > 300
          || segment.text() == null
          || segment.text().isBlank()
          || (segment.page() != null && (segment.page() < 1 || segment.page() > 2000))
          || (segment.sheet() != null && segment.sheet().length() > 100)
          || (segment.cell() != null && segment.cell().length() > 100)
          || (segment.confidence() != null
              && (!Double.isFinite(segment.confidence())
                  || segment.confidence() < 0
                  || segment.confidence() > 1)))
        throw new Failure("INVALID_RESPONSE", "文档处理服务返回的定位信息无效", false);
      characters += segment.text().length();
    }
    if (characters > 1_000_000
        || result.warnings().stream().anyMatch(value -> value == null || value.length() > 500))
      throw new Failure("INVALID_RESPONSE", "文档处理服务返回的内容超出允许范围", false);
    if (result.pages() != null) {
      if (!"pdf".equals(format) || result.pages().isEmpty() || result.pages().size() > 2000)
        throw new Failure("INVALID_RESPONSE", "解析页级报告无效", false);
      boolean[] hasText = new boolean[result.pages().size()];
      for (var segment : result.segments()) {
        if (segment.page() == null || segment.page() > hasText.length)
          throw new Failure("INVALID_RESPONSE", "解析页级报告与正文不一致", false);
        hasText[segment.page() - 1] = true;
      }
      for (int index = 0; index < result.pages().size(); index++) {
        var page = result.pages().get(index);
        if (page == null
            || page.page() != index + 1
            || page.state() == null
            || !List.of("TEXT", "NO_TEXT", "FAILED").contains(page.state())
            || hasText[index] != "TEXT".equals(page.state())
            || ("FAILED".equals(page.state())
                ? page.code() == null || !List.of("PAGE_ERROR", "IMAGE_LIMIT").contains(page.code())
                : page.code() != null))
          throw new Failure("INVALID_RESPONSE", "解析页级报告与正文不一致", false);
      }
    }
  }

  private String errorMessage(String code) {
    return switch (code) {
      case "PROTECTED_FILE" -> "文件已加密，请提供未加密的授权副本";
      case "NO_TEXT" -> "未识别到可用文字，请检查原件清晰度与内容";
      case "OCR_RESULT" -> "本地OCR返回无效结果，请检查识别服务后重试";
      case "MACRO_CONTENT" -> "文件包含宏或宏表，请另存为不含宏的XLSX";
      case "CONTENT_LIMIT",
          "PAGE_LIMIT",
          "CELL_LIMIT",
          "ARCHIVE_LIMIT",
          "IMAGE_LIMIT",
          "FILE_LIMIT" ->
          "文件内容超出当前处理上限，请拆分或缩小后重试";
      case "UNSAFE_XML" -> "文档包含不支持的XML实体声明";
      case "PROCESSING_TIMEOUT" -> "处理时间超过90秒，请拆分资料后重试";
      default -> "文件损坏或结构不受支持，请检查原件后重试";
    };
  }

  private static class LimitedBodySubscriber implements HttpResponse.BodySubscriber<String> {
    private final HttpResponse.BodySubscriber<String> delegate =
        HttpResponse.BodySubscribers.ofString(java.nio.charset.StandardCharsets.UTF_8);
    private java.util.concurrent.Flow.Subscription subscription;
    private long bytes;

    @Override
    public java.util.concurrent.CompletionStage<String> getBody() {
      return delegate.getBody();
    }

    @Override
    public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
      this.subscription = subscription;
      delegate.onSubscribe(subscription);
    }

    @Override
    public void onNext(List<java.nio.ByteBuffer> buffers) {
      for (var buffer : buffers) bytes += buffer.remaining();
      if (bytes > 8_000_000) {
        subscription.cancel();
        delegate.onError(new Failure("INVALID_RESPONSE", "解析结果超出允许范围", false));
        return;
      }
      delegate.onNext(buffers);
    }

    @Override
    public void onError(Throwable error) {
      delegate.onError(error);
    }

    @Override
    public void onComplete() {
      delegate.onComplete();
    }
  }
}
