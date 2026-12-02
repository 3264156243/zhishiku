package cn.zhixu.knowledge.processing;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.*;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class WebPageDeadlineTest {
  static long deadline(long millis) {
    return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
  }

  static InetAddress[] loopback() throws UnknownHostException {
    return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
  }

  @Test
  void dnsReturnsCheckedAddressesAndPreservesUnknownHostFailure() throws Exception {
    try (var client =
        new WebPageClient(
            host -> {
              if (host.equals("missing.example")) throw new UnknownHostException(host);
              return loopback();
            },
            Duration.ofSeconds(1))) {
      assertArrayEquals(loopback(), client.resolve("capture.example", deadline(2000)));
      assertThrows(
          UnknownHostException.class, () -> client.resolve("missing.example", deadline(2000)));
    }
  }

  @Test
  void stuckNativeDnsIsBoundedWithoutReleasingItsActualWorkerSlot() throws Exception {
    var release = new CountDownLatch(1);
    var finished = new CountDownLatch(2);
    var calls = new AtomicInteger();
    try (var client =
        new WebPageClient(
            host -> {
              calls.incrementAndGet();
              try {
                while (release.getCount() != 0) {
                  try {
                    release.await();
                  } catch (InterruptedException ignored) {
                    /* Model native DNS ignoring interruption. */
                  }
                }
                return loopback();
              } finally {
                finished.countDown();
              }
            },
            Duration.ofMillis(150))) {
      for (int index = 0; index < 2; index++) {
        long start = System.nanoTime();
        assertEquals(
            504,
            assertThrows(ApiException.class, () -> client.resolve("stuck.example", deadline(2000)))
                .status);
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1));
      }
      assertEquals(
          429,
          assertThrows(ApiException.class, () -> client.resolve("third.example", deadline(2000)))
              .status);
      assertEquals(2, calls.get(), "No third lookup or unbounded queue is permitted");
      release.countDown();
      assertTrue(finished.await(2, TimeUnit.SECONDS));
      long retryUntil = deadline(1000);
      while (true) {
        try {
          assertArrayEquals(loopback(), client.resolve("recovered.example", deadline(2000)));
          break;
        } catch (ApiException error) {
          if (error.status != 429 || System.nanoTime() >= retryUntil) throw error;
          Thread.sleep(10);
        }
      }
    } finally {
      release.countDown();
    }
  }

  @Test
  void dnsUsesTheSmallerRemainingOverallBudget() throws Exception {
    var release = new CountDownLatch(1);
    try (var client =
        new WebPageClient(
            host -> {
              try {
                release.await();
              } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
              }
              return loopback();
            },
            Duration.ofSeconds(3))) {
      long start = System.nanoTime();
      assertEquals(
          504,
          assertThrows(ApiException.class, () -> client.resolve("slow.example", deadline(100)))
              .status);
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1));
    } finally {
      release.countDown();
    }
  }

  @Test
  void expiredAndShutdownDnsNeverInvokeTheNativeResolver() throws Exception {
    var calls = new AtomicInteger();
    try (var client =
        new WebPageClient(
            host -> {
              calls.incrementAndGet();
              return loopback();
            },
            Duration.ofSeconds(1))) {
      assertEquals(
          504,
          assertThrows(ApiException.class, () -> client.resolve("capture.example", deadline(-1)))
              .status);
      client.close();
      assertEquals(
          503,
          assertThrows(ApiException.class, () -> client.resolve("capture.example", deadline(2000)))
              .status);
      assertEquals(0, calls.get());
    }
  }

  @Test
  void dnsInterruptionRestoresTheCallingThreadsInterruptFlag() throws Exception {
    var release = new CountDownLatch(1);
    try (var client =
        new WebPageClient(
            host -> {
              try {
                release.await();
              } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
              }
              return loopback();
            },
            Duration.ofSeconds(1))) {
      Thread.currentThread().interrupt();
      try {
        assertEquals(
            503,
            assertThrows(
                    ApiException.class, () -> client.resolve("capture.example", deadline(2000)))
                .status);
        assertTrue(Thread.currentThread().isInterrupted());
      } finally {
        Thread.interrupted();
      }
    } finally {
      release.countDown();
    }
  }

  @Test
  void stalledHeadersAreCancelledAndTheSameClientCanFetchAgain() throws Exception {
    var release = new CountDownLatch(1);
    var reached = new CountDownLatch(1);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var workers = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory());
    server.setExecutor(workers);
    server.createContext(
        "/slow",
        exchange -> {
          reached.countDown();
          try {
            release.await();
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
          } finally {
            exchange.close();
          }
        });
    server.createContext(
        "/fast",
        exchange -> {
          var body =
              "<title>恢复</title><body>下一次请求正常</body>"
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
          exchange.sendResponseHeaders(200, body.length);
          try (var out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    server.start();
    try (var client = new WebPageClient()) {
      String base = "http://capture.example:" + server.getAddress().getPort();
      long start = System.nanoTime();
      assertEquals(
          504,
          assertThrows(
                  ApiException.class,
                  () -> client.get(URI.create(base + "/slow"), loopback(), deadline(400)))
              .status);
      assertTrue(reached.await(1, TimeUnit.SECONDS));
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
      assertTrue(
          client
              .get(URI.create(base + "/fast"), loopback(), deadline(2000))
              .text()
              .contains("下一次请求正常"));
    } finally {
      release.countDown();
      server.stop(0);
      workers.shutdownNow();
    }
  }

  @Test
  void stalledBodyIsCancelledInsteadOfWaitingForTheSocketTimeout() throws Exception {
    var release = new CountDownLatch(1);
    var reached = new CountDownLatch(1);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          exchange.getResponseHeaders().set("Content-Type", "text/html");
          exchange.sendResponseHeaders(200, 0);
          try (var out = exchange.getResponseBody()) {
            out.write("<body>".getBytes());
            out.flush();
            reached.countDown();
            release.await();
          } catch (IOException ignored) {
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
          }
        });
    server.start();
    try (var client = new WebPageClient()) {
      long start = System.nanoTime();
      assertEquals(
          504,
          assertThrows(
                  ApiException.class,
                  () ->
                      client.get(
                          URI.create("http://capture.example:" + server.getAddress().getPort()),
                          loopback(),
                          deadline(400)))
              .status);
      assertTrue(reached.await(1, TimeUnit.SECONDS));
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
    } finally {
      release.countDown();
      server.stop(0);
    }
  }

  @Test
  void continuousSlowBodyCannotExtendTheOverallBudget() throws Exception {
    var disconnected = new CountDownLatch(1);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          exchange.getResponseHeaders().set("Content-Type", "text/html");
          exchange.sendResponseHeaders(200, 0);
          try (var out = exchange.getResponseBody()) {
            for (int index = 0; index < 200; index++) {
              out.write("<p>body</p>".getBytes());
              out.flush();
              Thread.sleep(20);
            }
          } catch (IOException ignored) {
            disconnected.countDown();
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
          }
        });
    server.start();
    try (var client = new WebPageClient()) {
      long start = System.nanoTime();
      assertEquals(
          504,
          assertThrows(
                  ApiException.class,
                  () ->
                      client.get(
                          URI.create("http://capture.example:" + server.getAddress().getPort()),
                          loopback(),
                          deadline(400)))
              .status);
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
      assertTrue(disconnected.await(2, TimeUnit.SECONDS), "Deadline must close the connection");
    } finally {
      server.stop(0);
    }
  }

  @Test
  void stalledTlsHandshakeIsAlsoCancelledAtTheDeadline() throws Exception {
    var reached = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        var worker = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
        var client = new WebPageClient()) {
      worker.submit(
          () -> {
            try (var connection = socket.accept()) {
              reached.countDown();
              release.await();
            } catch (IOException ignored) {
            } catch (InterruptedException error) {
              Thread.currentThread().interrupt();
            }
          });
      try {
        long start = System.nanoTime();
        assertEquals(
            504,
            assertThrows(
                    ApiException.class,
                    () ->
                        client.get(
                            URI.create("https://capture.example:" + socket.getLocalPort()),
                            loopback(),
                            deadline(400)))
                .status);
        assertTrue(reached.await(1, TimeUnit.SECONDS));
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
      } finally {
        release.countDown();
      }
    }
  }

  @Test
  void trustedHttpsStillVerifiesTheOriginalHostnameAndDefaultTrustRejectsFixture()
      throws Exception {
    try (var fixture = new TrustedWebFixture();
        var defaultClient = new WebPageClient()) {
      assertTrue(
          fixture.trustedRequest("capture.example", deadline(3000)).text().contains("弹簧生产线"));
      assertThrows(
          IOException.class, () -> fixture.trustedRequest("wrong.example", deadline(3000)));
      assertThrows(
          IOException.class,
          () ->
              defaultClient.get(
                  fixture.uri("capture.example", "/article"), loopback(), deadline(3000)));
      assertEquals(1, fixture.articles.get(), "Invalid TLS must fail before the HTTP handler runs");
    }
  }

  @Test
  void expiredHttpBudgetDoesNotOpenAnyConnection() throws Exception {
    var count = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          count.incrementAndGet();
          exchange.close();
        });
    server.start();
    try (var client = new WebPageClient()) {
      assertEquals(
          504,
          assertThrows(
                  ApiException.class,
                  () ->
                      client.get(
                          URI.create("http://capture.example:" + server.getAddress().getPort()),
                          loopback(),
                          deadline(-1)))
              .status);
      assertEquals(0, count.get());
    } finally {
      server.stop(0);
    }
  }
}
