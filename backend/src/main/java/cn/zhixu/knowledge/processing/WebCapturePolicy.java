package cn.zhixu.knowledge.processing;

import cn.zhixu.knowledge.common.ApiException;
import java.net.InetAddress;
import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class WebCapturePolicy {
  private final boolean enabled;
  private final Set<String> hosts;
  private final JdbcTemplate jdbc;

  public record Snapshot(long version, boolean enabled, Set<String> hosts) {}

  public WebCapturePolicy(boolean enabled, String allowedHosts) {
    this(enabled, allowedHosts, null);
  }

  @Autowired
  public WebCapturePolicy(
      @Value("${knowledge.web-capture.enabled:false}") boolean enabled,
      @Value("${knowledge.web-capture.allowed-hosts:}") String allowedHosts,
      JdbcTemplate jdbc) {
    this.enabled = enabled;
    this.jdbc = jdbc;
    hosts =
        Arrays.stream(allowedHosts.split(","))
            .map(String::strip)
            .filter(value -> !value.isEmpty())
            .map(value -> value.toLowerCase(Locale.ROOT))
            .collect(Collectors.toUnmodifiableSet());
  }

  public boolean enabled() {
    return snapshot(false).enabled();
  }

  public URI target(String value) {
    return target(value, snapshot(false));
  }

  public boolean deploymentEnabled() {
    return enabled;
  }

  public Snapshot snapshot(boolean lock) {
    if (jdbc == null) return new Snapshot(0, enabled, hosts);
    return jdbc.queryForObject(
        "SELECT version,enabled,allowed_hosts FROM web_capture_configuration WHERE id=1"
            + (lock ? " FOR UPDATE" : ""),
        (row, index) -> {
          Boolean configured = row.getObject("enabled", Boolean.class);
          String saved = row.getString("allowed_hosts");
          Set<String> effectiveHosts =
              saved == null
                  ? hosts
                  : Arrays.stream(saved.split("\n"))
                      .filter(value -> !value.isEmpty())
                      .collect(Collectors.toUnmodifiableSet());
          return new Snapshot(
              row.getLong("version"),
              enabled && (configured == null || configured),
              effectiveHosts);
        });
  }

  public void requireCurrent(Snapshot expected, boolean lock) {
    var current = snapshot(lock);
    if (current.version() != expected.version() || !current.enabled())
      throw new ApiException(409, "网页采集配置已变化，请重新核对后提交");
  }

  public URI target(String value, Snapshot current) {
    if (!current.enabled()) throw new ApiException(409, "网页采集已关闭，请联系管理员配置");
    try {
      var uri = URI.create(value);
      String scheme = uri.getScheme();
      String host = uri.getHost();
      if (value.length() > 512
          || host == null
          || uri.getRawUserInfo() != null
          || uri.getFragment() != null
          || !Set.of("http", "https").contains(scheme)
          || !host.matches("(?i)[a-z0-9-]+(?:\\.[a-z0-9-]+)+")
          || !host.matches("(?i).*[a-z].*")
          || !current.hosts().contains(host.toLowerCase(Locale.ROOT))
          || (uri.getPort() != -1 && uri.getPort() != (scheme.equals("https") ? 443 : 80))) {
        throw new IllegalArgumentException();
      }
      return uri;
    } catch (IllegalArgumentException error) {
      throw new ApiException(400, "链接须为白名单域名的 HTTP 或 HTTPS 标准端口地址，且不含账号或片段");
    }
  }

  public void requirePublic(InetAddress[] addresses) {
    if (addresses.length == 0) throw new ApiException(400, "域名没有可用的公网地址");
    for (var address : addresses) {
      byte[] bytes = address.getAddress();
      // First release uses public IPv4 only, avoiding mapped and transition IPv6 destinations.
      if (bytes.length != 4) throw new ApiException(400, "网页采集当前仅支持公网 IPv4 地址");
      int a = bytes[0] & 255, b = bytes[1] & 255, c = bytes[2] & 255;
      if (a == 0
          || a == 10
          || a == 127
          || a >= 224
          || (a == 100 && b >= 64 && b <= 127)
          || (a == 169 && b == 254)
          || (a == 172 && b >= 16 && b <= 31)
          || (a == 192 && (b == 168 || (b == 0 && (c == 0 || c == 2))))
          || (a == 192 && b == 88 && c == 99)
          || (a == 198 && (b == 18 || b == 19 || (b == 51 && c == 100)))
          || (a == 203 && b == 0 && c == 113)) {
        throw new ApiException(400, "链接解析到了受保护或保留地址，已阻止采集");
      }
    }
  }
}
