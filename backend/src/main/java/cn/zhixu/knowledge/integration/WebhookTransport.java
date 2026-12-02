package cn.zhixu.knowledge.integration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class WebhookTransport {
  private final URI destination;
  private final String fingerprint;
  private final byte[] secret;
  private final HttpClient client;

  public WebhookTransport(
      @Value("${knowledge.webhook.enabled:false}") boolean enabled,
      @Value("${knowledge.webhook.destination:}") String url,
      @Value("${knowledge.webhook.secret:}") String key) {
    if (!enabled) {
      destination = null;
      fingerprint = null;
      secret = null;
      client = null;
      return;
    }
    try {
      destination = URI.create(url);
      if (!"https".equalsIgnoreCase(destination.getScheme())
          || destination.getHost() == null
          || destination.getUserInfo() != null
          || destination.getQuery() != null
          || destination.getFragment() != null
          || !destination.normalize().equals(destination)
          || destination.getPort() > 65535
          || destination.getPort() == 0) throw new IllegalArgumentException();
      secret = Base64.getUrlDecoder().decode(key);
      if (secret.length != 32) throw new IllegalArgumentException();
      fingerprint =
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(destination.toASCIIString().getBytes(StandardCharsets.UTF_8)));
    } catch (IllegalArgumentException | GeneralSecurityException failure) {
      throw new IllegalArgumentException(
          "Webhook requires a fixed HTTPS destination and a 32-byte base64url key");
    }
    client =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(3))
            .build();
  }

  public boolean configured() {
    return destination != null;
  }

  String fingerprint() {
    return fingerprint;
  }

  static String signature(byte[] key, long timestamp, byte[] body) {
    try {
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));
      return "v1=" + HexFormat.of().formatHex(mac.doFinal(body));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  // Null denotes a transport failure with an uncertain receiver outcome.
  Integer post(long timestamp, byte[] body) {
    var request =
        HttpRequest.newBuilder(destination)
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
            .header("X-Knowledge-Timestamp", Long.toString(timestamp))
            .header("X-Knowledge-Signature", signature(secret, timestamp, body))
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build();
    var sent = client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
    try {
      return sent.get(6, TimeUnit.SECONDS).statusCode();
    } catch (InterruptedException e) {
      sent.cancel(true);
      Thread.currentThread().interrupt();
      return null;
    } catch (TimeoutException e) {
      sent.cancel(true);
      return null;
    } catch (ExecutionException e) {
      return null;
    }
  }
}
