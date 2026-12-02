package cn.zhixu.knowledge.processing;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyStore;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.*;

/** Explicit local transport adapter for tests; production public-address policy stays intact. */
public final class TrustedWebFixture implements AutoCloseable {
  private static final char[] PASSWORD = "fixture-only".toCharArray();
  private static final Path STORE = createStore();
  private final HttpsServer server;
  private final WebPageClient transport;
  public final AtomicInteger articles = new AtomicInteger();

  private static Path createStore() {
    try {
      var directory = Files.createTempDirectory("zhixu-capture-tls-");
      directory.toFile().deleteOnExit();
      var path = directory.resolve("capture.p12");
      path.toFile().deleteOnExit();
      var tool =
          Path.of(
              System.getProperty("java.home"),
              "bin",
              System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool");
      var process =
          new ProcessBuilder(
                  tool.toString(),
                  "-genkeypair",
                  "-alias",
                  "capture",
                  "-keyalg",
                  "EC",
                  "-groupname",
                  "secp256r1",
                  "-dname",
                  "CN=capture.example",
                  "-ext",
                  "SAN=dns:capture.example",
                  "-validity",
                  "2",
                  "-storetype",
                  "PKCS12",
                  "-keystore",
                  path.toString(),
                  "-storepass",
                  "fixture-only",
                  "-keypass",
                  "fixture-only",
                  "-noprompt")
              .redirectErrorStream(true)
              .start();
      if (!process.waitFor(20, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        throw new IllegalStateException("Test certificate generation timed out");
      }
      if (process.exitValue() != 0)
        throw new IllegalStateException("Test certificate generation failed");
      return path;
    } catch (Exception error) {
      throw new IllegalStateException("Cannot prepare local TLS fixture", error);
    }
  }

  public TrustedWebFixture() throws Exception {
    var store = KeyStore.getInstance("PKCS12");
    try (var input = Files.newInputStream(STORE)) {
      store.load(input, PASSWORD);
    }
    var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keys.init(store, PASSWORD);
    var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trust.init(store);
    var ssl = SSLContext.getInstance("TLS");
    ssl.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
    server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(ssl));
    server.createContext(
        "/article",
        exchange -> {
          articles.incrementAndGet();
          byte[] body =
              "<html><title>弹簧厂采集资料</title><body><h1>弹簧生产线</h1><p>本页是隔离测试的企业介绍。</p></body></html>"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
          exchange.sendResponseHeaders(200, body.length);
          try (var output = exchange.getResponseBody()) {
            output.write(body);
          }
        });
    server.createContext(
        "/redirect",
        exchange -> {
          exchange.getResponseHeaders().set("Location", "http://169.254.169.254/latest");
          exchange.sendResponseHeaders(302, -1);
          exchange.close();
        });
    transport = new WebPageClient(InetAddress::getAllByName, Duration.ofSeconds(3), ssl);
    server.start();
  }

  public URI uri(String hostname, String path) {
    return URI.create("https://" + hostname + ":" + server.getAddress().getPort() + path);
  }

  public WebPageClient.Response fetch(URI target, long deadline) throws java.io.IOException {
    if (!target.getHost().equals("capture.example") || !target.getScheme().equals("https"))
      throw new IllegalArgumentException("Fixture only accepts its named test origin");
    return transport.get(
        uri(target.getHost(), target.getRawPath()),
        new InetAddress[] {InetAddress.getByName("127.0.0.1")},
        deadline);
  }

  public WebPageClient.Response trustedRequest(String hostname, long deadline)
      throws java.io.IOException {
    return transport.get(
        uri(hostname, "/article"),
        new InetAddress[] {InetAddress.getByName("127.0.0.1")},
        deadline);
  }

  @Override
  public void close() {
    transport.close();
    server.stop(0);
  }
}
