package cn.zhixu.knowledge.integration;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.identity.AccountService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ApiCredentialService {
  public static final Set<String> SCOPES =
      Set.of(
          "LIBRARY_READ",
          "DOCUMENT_READ",
          "SEARCH",
          "DOCUMENT_UPLOAD",
          "DOCUMENT_SUBMIT",
          "DOCUMENT_REVIEW",
          "DOCUMENT_PUBLISH",
          OpenConversationService.SCOPE);

  public record Settings(
      String name, Set<String> scopes, Set<Long> libraryIds, Instant expiresAt) {}

  public record View(
      String id,
      String name,
      String maskedKey,
      List<String> scopes,
      List<Long> libraryIds,
      Instant createdAt,
      Instant expiresAt,
      Instant lastUsedAt,
      String state,
      long version) {}

  public record Issued(View credential, String secret) {}

  private record Row(
      String id,
      long userId,
      String name,
      String hash,
      long accountVersion,
      long version,
      Instant created,
      Instant expiry,
      Instant revoked,
      Instant used) {}

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final ContentRepository content;
  private final AuditService audit;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();

  public ApiCredentialService(
      JdbcTemplate jdbc,
      AccountService accounts,
      ContentRepository content,
      AuditService audit,
      Clock clock) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.content = content;
    this.audit = audit;
    this.clock = clock;
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  private AccountService.Account account(String actor) {
    var user = accounts.require(actor);
    if (user.mustChangePassword()) throw ApiException.forbidden();
    return user;
  }

  private Row row(String id, boolean lock) {
    if (id == null || !id.matches("[a-f0-9]{32}")) throw ApiException.hidden();
    var rows =
        jdbc.query(
            "SELECT * FROM api_credential WHERE id=?" + (lock ? " FOR UPDATE" : ""),
            (r, i) ->
                new Row(
                    r.getString("id"),
                    r.getLong("user_id"),
                    r.getString("name"),
                    r.getString("secret_hash"),
                    r.getLong("account_version"),
                    r.getLong("version"),
                    instant(r.getTimestamp("created_at")),
                    instant(r.getTimestamp("expires_at")),
                    instant(r.getTimestamp("revoked_at")),
                    instant(r.getTimestamp("last_used_at"))),
            id);
    if (rows.isEmpty()) throw ApiException.hidden();
    return rows.getFirst();
  }

  private static Instant instant(Timestamp value) {
    return value == null ? null : value.toInstant();
  }

  private Row owned(String actor, String id, boolean lock) {
    var user = account(actor);
    var value = row(id, lock);
    if (value.userId() != user.id()) throw ApiException.hidden();
    return value;
  }

  private String state(Row r, AccountService.Account user) {
    if (r.revoked() != null) return "REVOKED";
    if (r.accountVersion() != user.authVersion()) return "INVALIDATED";
    if (!now().isBefore(r.expiry())) return "EXPIRED";
    return "ACTIVE";
  }

  private View view(Row r, AccountService.Account user) {
    return new View(
        r.id(),
        r.name(),
        "zk_" + r.id() + ".••••",
        scopes(r.id()),
        libraries(r.id()),
        r.created(),
        r.expiry(),
        r.used(),
        state(r, user),
        r.version());
  }

  private List<String> scopes(String id) {
    return jdbc.queryForList(
        "SELECT scope FROM api_credential_scope WHERE credential_id=? ORDER BY scope",
        String.class,
        id);
  }

  private List<Long> libraries(String id) {
    return jdbc.queryForList(
        "SELECT library_id FROM api_credential_library WHERE credential_id=? ORDER BY library_id",
        Long.class,
        id);
  }

  public List<View> list(String actor) {
    var user = account(actor);
    return jdbc
        .queryForList(
            "SELECT id FROM api_credential WHERE user_id=? ORDER BY CASE WHEN revoked_at IS NULL"
                + " AND expires_at>? AND account_version=? THEN 0 ELSE 1 END,created_at DESC,id"
                + " LIMIT 200",
            String.class,
            user.id(),
            Timestamp.from(now()),
            user.authVersion())
        .stream()
        .map(id -> view(row(id, false), user))
        .toList();
  }

  private void validate(String actor, Settings settings) {
    if (settings == null
        || settings.name() == null
        || settings.name().strip().isEmpty()
        || settings.name().strip().codePointCount(0, settings.name().strip().length()) > 100
        || settings.name().codePoints().anyMatch(Character::isISOControl))
      throw new ApiException(400, "凭据名称需1至100字符");
    if (settings.scopes() == null
        || settings.scopes().isEmpty()
        || !SCOPES.containsAll(settings.scopes())) throw new ApiException(400, "请选择支持的操作作用域");
    if (settings.libraryIds() == null
        || settings.libraryIds().isEmpty()
        || settings.libraryIds().size() > 20
        || settings.libraryIds().stream().anyMatch(id -> id == null || id < 1))
      throw new ApiException(400, "请选择1至20个知识库");
    Instant time = now();
    if (settings.expiresAt() == null
        || settings.expiresAt().isBefore(time.plusSeconds(60))
        || settings.expiresAt().isAfter(time.plus(Duration.ofDays(365))))
      throw new ApiException(400, "到期时间需在1分钟至365天之间");
    long user = account(actor).id();
    for (long library : settings.libraryIds().stream().sorted().toList()) {
      content.lock(library);
      content.role(library, user);
    }
  }

  private String secret() {
    byte[] bytes = new byte[32];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private String hash(String secret) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(secret.getBytes(StandardCharsets.US_ASCII)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private void saveScope(String id, Settings settings) {
    jdbc.update("DELETE FROM api_credential_scope WHERE credential_id=?", id);
    jdbc.update("DELETE FROM api_credential_library WHERE credential_id=?", id);
    for (String scope : settings.scopes())
      jdbc.update("INSERT INTO api_credential_scope VALUES (?,?)", id, scope);
    for (long library : settings.libraryIds())
      jdbc.update("INSERT INTO api_credential_library VALUES (?,?)", id, library);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Issued create(String actor, Settings settings) {
    var user = account(actor);
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
    user = account(actor);
    validate(actor, settings);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM api_credential WHERE user_id=? AND revoked_at IS NULL AND"
                + " expires_at>? AND account_version=?",
            Long.class,
            user.id(),
            Timestamp.from(now()),
            user.authVersion())
        >= 20) throw new ApiException(409, "每个账号最多保留20份有效凭据");
    String id = UUID.randomUUID().toString().replace("-", "");
    String secret = secret();
    jdbc.update(
        "INSERT INTO"
            + " api_credential(id,user_id,name,secret_hash,account_version,created_at,expires_at)"
            + " VALUES (?,?,?,?,?,?,?)",
        id,
        user.id(),
        settings.name().strip(),
        hash(secret),
        user.authVersion(),
        Timestamp.from(now()),
        Timestamp.from(settings.expiresAt().truncatedTo(ChronoUnit.MICROS)));
    saveScope(id, settings);
    audit.record(actor, "API_CREDENTIAL_CREATED", "API_CREDENTIAL", id);
    return new Issued(view(row(id, false), user), "zk_" + id + "." + secret);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Issued rotate(String actor, String id, long version, Settings settings) {
    Row current = owned(actor, id, true);
    var user = account(actor);
    if (current.version() != version) throw ApiException.conflict();
    if (!state(current, user).equals("ACTIVE")) throw new ApiException(409, "凭据已失效，请创建新凭据");
    validate(actor, settings);
    // Rotation narrows the prior grant. A new grant requires creating another credential.
    if (!scopes(id).containsAll(settings.scopes())
        || !libraries(id).containsAll(settings.libraryIds()))
      throw new ApiException(400, "轮换时只能保留或缩小原作用域");
    String secret = secret();
    jdbc.update(
        "UPDATE api_credential SET name=?,secret_hash=?,version=version+1,expires_at=? WHERE id=?",
        settings.name().strip(),
        hash(secret),
        Timestamp.from(settings.expiresAt().truncatedTo(ChronoUnit.MICROS)),
        id);
    saveScope(id, settings);
    audit.record(actor, "API_CREDENTIAL_ROTATED", "API_CREDENTIAL", id);
    return new Issued(view(row(id, false), user), "zk_" + id + "." + secret);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void revoke(String actor, String id, long version) {
    Row current = owned(actor, id, true);
    if (current.revoked() != null) return;
    if (current.version() != version) throw ApiException.conflict();
    jdbc.update(
        "UPDATE api_credential SET revoked_at=?,version=version+1 WHERE id=?",
        Timestamp.from(now()),
        id);
    audit.record(actor, "API_CREDENTIAL_REVOKED", "API_CREDENTIAL", id);
  }

  private ApiException invalid() {
    return new ApiException(401, "API凭据无效或已失效");
  }

  private AccountService.Account valid(Row r) {
    String username =
        jdbc.queryForObject("SELECT username FROM app_user WHERE id=?", String.class, r.userId());
    try {
      var user = account(username);
      if (!state(r, user).equals("ACTIVE")) throw invalid();
      return user;
    } catch (ApiException failure) {
      throw invalid();
    }
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public ApiCredentialPrincipal authenticate(String token) {
    if (token == null || !token.matches("zk_[a-f0-9]{32}\\.[A-Za-z0-9_-]{43}")) throw invalid();
    Row r;
    try {
      r = row(token.substring(3, 35), true);
    } catch (ApiException failure) {
      throw invalid();
    }
    if (!MessageDigest.isEqual(
        r.hash().getBytes(StandardCharsets.US_ASCII),
        hash(token.substring(36)).getBytes(StandardCharsets.US_ASCII))) throw invalid();
    var user = valid(r);
    long minute = now().getEpochSecond() / 60;
    int admitted =
        jdbc.update(
            "UPDATE api_credential SET rate_count=CASE WHEN rate_minute=? THEN rate_count+1 ELSE 1"
                + " END,rate_minute=? WHERE id=? AND (rate_minute<>? OR rate_count<60)",
            minute,
            minute,
            r.id(),
            minute);
    if (admitted != 1) throw new ApiException(429, "API请求过于频繁，请稍后重试");
    return new ApiCredentialPrincipal(r.id(), user.username(), r.version());
  }

  // Invoked inside the operation transaction. Holding this row serializes revoke/rotation
  // against reads, and prevents an earlier filter authentication from outliving its grant.
  public void authorize(ApiCredentialPrincipal principal, String scope, Long library) {
    checkAuthorization(principal, scope, library, true);
  }

  public void checkCurrent(ApiCredentialPrincipal principal, String scope, long library) {
    checkAuthorization(principal, scope, library, false);
  }

  private void checkAuthorization(
      ApiCredentialPrincipal principal, String scope, Long library, boolean lock) {
    Row r = row(principal.credentialId(), lock);
    var user = valid(r);
    if (!user.username().equals(principal.username()) || r.version() != principal.version())
      throw invalid();
    if (!scopes(r.id()).contains(scope)) throw ApiException.forbidden();
    if (library != null && !libraries(r.id()).contains(library)) throw ApiException.hidden();
  }

  public List<Long> allowedLibraries(ApiCredentialPrincipal principal) {
    return libraries(principal.credentialId());
  }

  public void used(ApiCredentialPrincipal principal, String operation) {
    var row = row(principal.credentialId(), false);
    valid(row);
    if (row.version() != principal.version()) throw invalid();
    jdbc.update(
        "UPDATE api_credential SET last_used_at=? WHERE id=?",
        Timestamp.from(now()),
        principal.credentialId());
    audit.record(
        principal.username(), "API_V1_" + operation, "API_CREDENTIAL", principal.credentialId());
  }
}
