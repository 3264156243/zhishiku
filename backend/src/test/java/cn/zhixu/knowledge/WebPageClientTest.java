package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.processing.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class WebPageClientTest {
  @Test
  void privateReservedAndIpv6AddressesAreRejected() throws Exception {
    var policy = new WebCapturePolicy(true, "capture.example");
    for (String address :
        java.util.List.of(
            "0.1.2.3",
            "10.1.2.3",
            "100.64.0.1",
            "127.0.0.1",
            "169.254.169.254",
            "172.31.0.1",
            "192.168.1.1",
            "192.0.2.1",
            "198.18.0.1",
            "198.51.100.1",
            "203.0.113.1",
            "224.0.0.1",
            "::1",
            "2001:db8::1")) {
      var addresses = new InetAddress[] {InetAddress.getByName(address)};
      assertThrows(ApiException.class, () -> policy.requirePublic(addresses), address);
    }
    assertDoesNotThrow(
        () -> policy.requirePublic(new InetAddress[] {InetAddress.getByName("1.1.1.1")}));
  }

  @Test
  void chunkedOversizedBodyIsStoppedAtLimit() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          exchange.getResponseHeaders().set("Content-Type", "text/html");
          exchange.sendResponseHeaders(200, 0);
          try (var out = exchange.getResponseBody()) {
            byte[] block = new byte[8192];
            for (int i = 0; i < 300; i++) out.write(block);
          } catch (java.io.IOException disconnected) {
            // The bounded client closes the connection as soon as the body exceeds its limit.
          }
        });
    server.start();
    try (var client = new WebPageClient()) {
      var addresses = new InetAddress[] {InetAddress.getByName("127.0.0.1")};
      var target = URI.create("http://capture.example:" + server.getAddress().getPort() + "/");
      var error =
          assertThrows(
              ApiException.class,
              () -> client.get(target, addresses, System.nanoTime() + 20_000_000_000L));
      assertEquals(413, error.status);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void pinnedConnectionUsesCheckedAddressAndNeverFollowsRedirect() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var trap = new AtomicInteger();
    server.createContext(
        "/article",
        exchange -> {
          byte[] bytes =
              "<title>真实 HTTP 夹具</title><body>正文</body>".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
          exchange.sendResponseHeaders(200, bytes.length);
          try (var out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.createContext(
        "/redirect",
        exchange -> {
          exchange
              .getResponseHeaders()
              .set("Location", "http://127.0.0.1:" + server.getAddress().getPort() + "/trap");
          exchange.sendResponseHeaders(302, -1);
          exchange.close();
        });
    server.createContext(
        "/trap",
        exchange -> {
          trap.incrementAndGet();
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.start();
    try (var client = new WebPageClient()) {
      var approved = new InetAddress[] {InetAddress.getByName("127.0.0.1")};
      String url = "http://capture.example:" + server.getAddress().getPort();
      var article =
          client.get(URI.create(url + "/article"), approved, System.nanoTime() + 20_000_000_000L);
      assertTrue(article.text().contains("正文"));
      var redirect =
          client.get(URI.create(url + "/redirect"), approved, System.nanoTime() + 20_000_000_000L);
      assertEquals(302, redirect.status());
      assertEquals(0, trap.get());
      assertThrows(
          ApiException.class,
          () -> new WebCapturePolicy(true, "capture.example").requirePublic(approved));
    } finally {
      server.stop(0);
    }
  }
}
