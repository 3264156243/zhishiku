package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.processing.ParserClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ParserClientTest {
  @TempDir Path directory;

  private ParserClient.Failure failureFor(String response) throws Exception {
    return failureFor(response, 200);
  }

  private ParserClient.Failure failureFor(String response, int status) throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/parse",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status, bytes.length);
          try (var output = exchange.getResponseBody()) {
            output.write(bytes);
          } catch (java.io.IOException ignored) {
          }
          exchange.close();
        });
    server.start();
    try {
      var client =
          new ParserClient(
              new ObjectMapper(),
              "http://127.0.0.1:" + server.getAddress().getPort(),
              "test-token");
      Path file = directory.resolve("input.pdf");
      Files.writeString(file, "%PDF-test");
      return assertThrows(ParserClient.Failure.class, () -> client.parse(file, "pdf", () -> true));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void invalidJsonIsPermanentFailure() throws Exception {
    var failure = failureFor("{broken");
    assertEquals("INVALID_RESPONSE", failure.code);
    assertFalse(failure.retryable);
  }

  @Test
  void invalidOcrResultIsExplicitPermanentFailureWithoutProviderDetails() throws Exception {
    var failure =
        failureFor(
            "{\"code\":\"OCR_RESULT\",\"message\":\"private engine path and raw output\"}", 422);
    assertEquals("OCR_RESULT", failure.code);
    assertFalse(failure.retryable);
    assertTrue(failure.getMessage().contains("OCR"));
    assertFalse(failure.getMessage().contains("private"));
  }

  @Test
  void lowConfidenceTextKeepsItsLocationAndWarning() {
    var segment = new ParserClient.Segment("第2页 · 第1行", "合同候选12500元", 2, null, null, 0.72);
    var result =
        new ParserClient.Result(
            java.util.List.of(segment),
            java.util.List.of("第2页：存在低置信度识别内容，请对照原件核查"),
            java.util.List.of(
                new ParserClient.PageResult(1, "NO_TEXT", null),
                new ParserClient.PageResult(2, "TEXT", null)));
    assertDoesNotThrow(() -> ParserClient.validate(result, "pdf"));
    assertEquals(0.72, result.segments().getFirst().confidence());
    assertEquals(2, result.segments().getFirst().page());
    assertEquals(1, result.warnings().size());
  }

  @Test
  void nonfiniteAndOutOfRangeOcrConfidenceIsRejected() {
    for (double score : new double[] {Double.NaN, Double.POSITIVE_INFINITY, -0.01, 1.01}) {
      var segment = new ParserClient.Segment("图片文字", "候选正文", 1, null, null, score);
      assertThrows(
          ParserClient.Failure.class,
          () ->
              ParserClient.validate(
                  new ParserClient.Result(java.util.List.of(segment), java.util.List.of()), "png"));
    }
  }

  @Test
  void oversizedResponseIsStoppedAtTransportBoundary() throws Exception {
    var failure = failureFor("x".repeat(8_000_001));
    assertEquals("INVALID_RESPONSE", failure.code);
    assertFalse(failure.retryable);
  }

  @Test
  void invalidLocationIsPermanentFailure() throws Exception {
    var failure =
        failureFor(
            "{\"segments\":[{\"label\":\"page\",\"text\":\"value\",\"page\":0}],\"warnings\":[]}");
    assertEquals("INVALID_RESPONSE", failure.code);
    assertFalse(failure.retryable);
  }

  @Test
  void acceptsConsistentPartialPdfAndBlankPdf() {
    var text = new ParserClient.Segment("第1页", "正文", 1, null, null, null);
    assertDoesNotThrow(
        () ->
            ParserClient.validate(
                new ParserClient.Result(
                    java.util.List.of(text),
                    java.util.List.of(),
                    java.util.List.of(
                        new ParserClient.PageResult(1, "TEXT", null),
                        new ParserClient.PageResult(2, "FAILED", "PAGE_ERROR"))),
                "pdf"));
    assertDoesNotThrow(
        () ->
            ParserClient.validate(
                new ParserClient.Result(
                    java.util.List.of(),
                    java.util.List.of(),
                    java.util.List.of(new ParserClient.PageResult(1, "NO_TEXT", null))),
                "pdf"));
  }

  @Test
  void rejectsNonContiguousDuplicateAndUnboundedPages() {
    for (var pages :
        java.util.List.of(
            java.util.List.of(new ParserClient.PageResult(2, "NO_TEXT", null)),
            java.util.List.of(
                new ParserClient.PageResult(1, "NO_TEXT", null),
                new ParserClient.PageResult(1, "NO_TEXT", null)),
            java.util.stream.IntStream.rangeClosed(1, 2001)
                .mapToObj(n -> new ParserClient.PageResult(n, "NO_TEXT", null))
                .toList()))
      assertThrows(
          ParserClient.Failure.class,
          () ->
              ParserClient.validate(
                  new ParserClient.Result(java.util.List.of(), java.util.List.of(), pages), "pdf"));
  }

  @Test
  void rejectsTextOnFailedOrMissingPage() {
    var text = new ParserClient.Segment("第1页", "正文", 1, null, null, null);
    assertThrows(
        ParserClient.Failure.class,
        () ->
            ParserClient.validate(
                new ParserClient.Result(
                    java.util.List.of(text),
                    java.util.List.of(),
                    java.util.List.of(new ParserClient.PageResult(1, "FAILED", "PAGE_ERROR"))),
                "pdf"));
    var missing = new ParserClient.Segment("无页码", "正文", null, null, null, null);
    assertThrows(
        ParserClient.Failure.class,
        () ->
            ParserClient.validate(
                new ParserClient.Result(
                    java.util.List.of(missing),
                    java.util.List.of(),
                    java.util.List.of(new ParserClient.PageResult(1, "TEXT", null))),
                "pdf"));
  }

  @Test
  void rejectsUnknownStateAndInjectedFailureDetails() {
    for (var page :
        java.util.List.of(
            new ParserClient.PageResult(1, "OTHER", null),
            new ParserClient.PageResult(1, "FAILED", "raw provider error"),
            new ParserClient.PageResult(1, "NO_TEXT", "PAGE_ERROR")))
      assertThrows(
          ParserClient.Failure.class,
          () ->
              ParserClient.validate(
                  new ParserClient.Result(
                      java.util.List.of(), java.util.List.of(), java.util.List.of(page)),
                  "pdf"));
  }

  @Test
  void rejectsPageReportForNonPdfAndMissingTextInTextPage() {
    assertThrows(
        ParserClient.Failure.class,
        () ->
            ParserClient.validate(
                new ParserClient.Result(
                    java.util.List.of(),
                    java.util.List.of(),
                    java.util.List.of(new ParserClient.PageResult(1, "NO_TEXT", null))),
                "png"));
    assertThrows(
        ParserClient.Failure.class,
        () ->
            ParserClient.validate(
                new ParserClient.Result(
                    java.util.List.of(),
                    java.util.List.of(),
                    java.util.List.of(new ParserClient.PageResult(1, "TEXT", null))),
                "pdf"));
  }
}
