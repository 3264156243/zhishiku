package cn.zhixu.knowledge.processing;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WebCaptureConfigurationService {
  public record Configuration(
      long version,
      boolean enabled,
      boolean deploymentEnabled,
      boolean configured,
      List<String> allowedHosts,
      String updatedBy,
      Instant updatedAt) {}

  private final WebCapturePolicy policy;
  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final AuditService audit;

  public WebCaptureConfigurationService(
      WebCapturePolicy policy, JdbcTemplate jdbc, AccountService accounts, AuditService audit) {
    this.policy = policy;
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.audit = audit;
  }

  private void requireAdmin(String actor) {
    accounts.requireAdmin(actor);
    if (accounts.require(actor).mustChangePassword()) throw ApiException.forbidden();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Configuration read(String actor) {
    requireAdmin(actor);
    policy.snapshot(true);
    return view();
  }

  private Configuration view() {
    var snapshot = policy.snapshot(false);
    return jdbc.queryForObject(
        "SELECT enabled,updated_by,updated_at FROM web_capture_configuration WHERE id=1",
        (row, index) ->
            new Configuration(
                snapshot.version(),
                snapshot.enabled(),
                policy.deploymentEnabled(),
                row.getObject("enabled") != null,
                snapshot.hosts().stream().sorted().toList(),
                row.getString("updated_by"),
                row.getTimestamp("updated_at") == null
                    ? null
                    : row.getTimestamp("updated_at").toInstant()));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Configuration save(String actor, boolean enabled, List<String> hosts, long version) {
    requireAdmin(actor);
    policy.snapshot(true);
    requireAdmin(actor);
    if (enabled && !policy.deploymentEnabled())
      throw new ApiException(409, "部署配置尚未允许网页采集，请先由部署管理员开启外网访问");
    var normalized = new TreeSet<String>();
    if (hosts == null || hosts.size() > 50) throw new ApiException(400, "最多配置 50 个完整域名");
    for (String value : hosts) {
      if (value == null) throw new ApiException(400, "请输入完整域名");
      String host = value.strip().toLowerCase(Locale.ROOT);
      if (host.length() > 253
          || !host.matches(
              "(?=.{1,253}$)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+")
          || !host.matches(".*[a-z].*")) throw new ApiException(400, "白名单仅填写完整域名，不含协议、端口、路径或通配符");
      normalized.add(host);
    }
    if (enabled && normalized.isEmpty()) throw new ApiException(400, "启用前请至少添加一个允许采集的域名");
    if (jdbc.update(
            "UPDATE web_capture_configuration SET enabled=?,allowed_hosts=?,version=version+1,"
                + "updated_by=?,updated_at=CURRENT_TIMESTAMP(6) WHERE id=1 AND version=?",
            enabled,
            String.join("\n", normalized),
            actor,
            version)
        != 1) throw ApiException.conflict();
    audit.record(actor, "WEB_CAPTURE_CONFIGURATION_UPDATED", "WEB_CAPTURE_CONFIGURATION", 1);
    return view();
  }
}
