package cn.zhixu.knowledge.processing;

import cn.zhixu.knowledge.common.ApiException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.util.Timeout;
import org.springframework.stereotype.Component;

@Component
public class WebPageClient implements AutoCloseable {
  public record Response(int status, String location, String text) {}

  @FunctionalInterface
  interface HostLookup {
    InetAddress[] resolve(String host) throws UnknownHostException;
  }

  private final HostLookup lookup;
  private final long dnsTimeoutNanos;
  private final ThreadPoolExecutor dns;
  private final ScheduledThreadPoolExecutor deadlines;
  private final javax.net.ssl.SSLContext tls;

  public WebPageClient() {
    this(InetAddress::getAllByName, Duration.ofSeconds(3));
  }

  WebPageClient(HostLookup lookup, Duration dnsTimeout) {
    this(lookup, dnsTimeout, null);
  }

  WebPageClient(HostLookup lookup, Duration dnsTimeout, javax.net.ssl.SSLContext tls) {
    if (dnsTimeout.isNegative() || dnsTimeout.isZero())
      throw new IllegalArgumentException("DNS timeout must be positive");
    this.lookup = lookup;
    this.tls = tls;
    dnsTimeoutNanos = dnsTimeout.toNanos();
    // Native lookups may ignore interruption. They keep their slot until actually finished.
    dns =
        new ThreadPoolExecutor(
            0,
            2,
            30,
            TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            Thread.ofPlatform().daemon().name("web-capture-dns-", 0).factory());
    deadlines =
        new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().daemon().name("web-capture-deadline-", 0).factory());
    deadlines.setRemoveOnCancelPolicy(true);
    deadlines.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
  }

  public InetAddress[] resolve(String host, long deadline) throws IOException {
    long waitNanos = Math.min(remaining(deadline), dnsTimeoutNanos);
    java.util.concurrent.Future<InetAddress[]> pending;
    try {
      pending = dns.submit(() -> lookup.resolve(host));
    } catch (RejectedExecutionException error) {
      throw new ApiException(dns.isShutdown() ? 503 : 429, "网页域名解析暂不可用，请稍后重试");
    }
    try {
      var result = pending.get(Math.min(waitNanos, remaining(deadline)), TimeUnit.NANOSECONDS);
      remaining(deadline);
      return result;
    } catch (TimeoutException error) {
      throw new ApiException(504, "网页域名解析超时，请稍后重试");
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new ApiException(503, "网页采集已中断，请重试");
    } catch (ExecutionException error) {
      if (error.getCause() instanceof IOException cause) throw cause;
      throw new IOException("Domain lookup failed", error.getCause());
    } finally {
      pending.cancel(true);
    }
  }

  static long remaining(long deadline) {
    long nanos = deadline - System.nanoTime();
    if (nanos <= 0) throw new ApiException(504, "网页采集超时，请稍后重试");
    return nanos;
  }

  @Override
  @PreDestroy
  public void close() {
    dns.shutdownNow();
    deadlines.shutdownNow();
  }

  public Response get(URI target, InetAddress[] approved, long deadline) throws IOException {
    remaining(deadline);
    // The connection uses the exact checked addresses, with the original hostname for TLS
    // verification.
    DnsResolver resolver =
        new DnsResolver() {
          public InetAddress[] resolve(String host) throws UnknownHostException {
            if (!host.equalsIgnoreCase(target.getHost())) throw new UnknownHostException();
            return approved.clone();
          }

          public String resolveCanonicalHostname(String host) throws UnknownHostException {
            if (!host.equalsIgnoreCase(target.getHost())) throw new UnknownHostException();
            return target.getHost();
          }
        };
    var connectionBuilder =
        PoolingHttpClientConnectionManagerBuilder.create()
            .setDnsResolver(resolver)
            .setDefaultConnectionConfig(
                ConnectionConfig.custom()
                    .setConnectTimeout(Timeout.ofSeconds(5))
                    .setSocketTimeout(Timeout.ofSeconds(5))
                    .build());
    if (tls != null)
      connectionBuilder.setTlsSocketStrategy(
          ClientTlsStrategyBuilder.create().setSslContext(tls).buildClassic());
    var connections = connectionBuilder.build();
    try (var client =
        HttpClients.custom()
            .setConnectionManager(connections)
            .disableRedirectHandling()
            .disableAutomaticRetries()
            .disableCookieManagement()
            .disableContentCompression()
            .setDefaultRequestConfig(
                RequestConfig.custom()
                    .setConnectionRequestTimeout(Timeout.ofSeconds(3))
                    .setResponseTimeout(Timeout.ofSeconds(5))
                    .setHardCancellationEnabled(true)
                    .build())
            .build()) {
      var request = new HttpGet(target);
      request.setHeader("Accept", "text/html,text/plain");
      request.setHeader("Accept-Encoding", "identity");
      request.setHeader("User-Agent", "Zhixu-Knowledge-Capture/1.0");
      java.util.concurrent.ScheduledFuture<?> timeout;
      try {
        timeout =
            deadlines.schedule(() -> request.cancel(), remaining(deadline), TimeUnit.NANOSECONDS);
      } catch (RejectedExecutionException error) {
        throw new ApiException(503, "网页采集暂不可用，请稍后重试");
      }
      try {
        var response = client.execute(request);
        try {
          remaining(deadline);
          int status = response.getCode();
          if (status >= 300 && status < 400) {
            var location = response.getFirstHeader("Location");
            return new Response(status, location == null ? null : location.getValue(), "");
          }
          if (status != 200) throw new ApiException(502, "网页站点未返回可采集内容");
          var encoding = response.getFirstHeader("Content-Encoding");
          if (encoding != null && !encoding.getValue().equalsIgnoreCase("identity"))
            throw new ApiException(415, "网页返回了不支持的压缩编码");
          var entity = response.getEntity();
          if (entity == null) throw new ApiException(422, "网页没有正文");
          var type =
              ContentType.parse(entity.getContentType() == null ? "" : entity.getContentType());
          if (type == null
              || !java.util.Set.of("text/html", "text/plain").contains(type.getMimeType()))
            throw new ApiException(415, "仅支持静态 HTML 或纯文本网页");
          if (entity.getContentLength() > 2097152) throw new ApiException(413, "网页超过 2 MiB 采集上限");
          try (var input = entity.getContent();
              var output = new java.io.ByteArrayOutputStream()) {
            byte[] block = new byte[8192];
            for (int length; (length = input.read(block)) != -1; ) {
              remaining(deadline);
              if (output.size() + length > 2097152) throw new ApiException(413, "网页超过 2 MiB 采集上限");
              output.write(block, 0, length);
            }
            var charset = type.getCharset() == null ? StandardCharsets.UTF_8 : type.getCharset();
            String html = output.toString(charset);
            remaining(deadline);
            if (type.getMimeType().equals("text/plain")) {
              html =
                  "<html><title>网页文本</title><body><pre>"
                      + html.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                      + "</pre></body></html>";
            }
            return new Response(status, null, html);
          }
        } finally {
          response.close(org.apache.hc.core5.io.CloseMode.IMMEDIATE);
        }
      } catch (IOException error) {
        if (deadline - System.nanoTime() <= 0 || error instanceof java.net.SocketTimeoutException)
          throw new ApiException(504, "网页采集超时，请稍后重试");
        throw error;
      } finally {
        timeout.cancel(false);
      }
    }
  }
}
