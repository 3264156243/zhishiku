package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Library locking serializes grants, lease generations and revision writes across instances. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class DocumentEditLeaseService {
  public record State(
      boolean active,
      boolean mine,
      Long holderId,
      String holderName,
      Instant expiresAt,
      long fence,
      Instant serverTime) {}

  public record Granted(
      boolean active,
      boolean mine,
      Long holderId,
      String holderName,
      Instant expiresAt,
      long fence,
      Instant serverTime,
      String token) {
    @Override
    public String toString() {
      return "EditLeaseGrant[redacted]";
    }
  }

  /** Secret-bearing proof must never be logged or placed in a URL. */
  public record Proof(String token, Long fence) {
    @Override
    public String toString() {
      return "EditLeaseProof[redacted]";
    }
  }

  private record Row(Long holder, long authVersion, String hash, long fence, Instant expires) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();

  public DocumentEditLeaseService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      AuditService audit,
      Clock clock) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
    this.clock = clock;
  }

  public static Proof proof(String token, String fence) {
    if (token == null && fence == null) return null;
    if (token == null
        || fence == null
        || !token.matches("[A-Za-z0-9_-]{43}")
        || !fence.matches("[1-9][0-9]{0,18}")) throw new ApiException(400, "编辑凭证格式无效");
    try {
      return new Proof(token, Long.parseLong(fence));
    } catch (NumberFormatException invalid) {
      throw new ApiException(400, "编辑凭证格式无效");
    }
  }

  private static void validate(Proof proof) {
    if (proof == null
        || proof.token() == null
        || proof.fence() == null
        || proof.fence() < 1
        || !proof.token().matches("[A-Za-z0-9_-]{43}")) throw new ApiException(400, "编辑凭证格式无效");
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  private AccountService.Account writer(String actor, long document) {
    var initial = content.metadata(document);
    content.lock(initial.libraryId());
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    content.requireReadable(document, account.id());
    if (!content.has(initial.libraryId(), account.id(), "EDIT")) throw ApiException.forbidden();
    content.requireWritable(initial.libraryId());
    var current = content.metadata(document);
    if (!"PUBLISHED".equals(current.status()) || !"READY".equals(current.parseState()))
      throw new ApiException(409, "资料发布就绪后可编辑修订");
    return account;
  }

  private Row row(long document) {
    var rows =
        jdbc.query(
            "SELECT holder_id,holder_auth_version,token_hash,fence,expires_at FROM"
                + " document_edit_lease WHERE document_id=?",
            (r, i) ->
                new Row(
                    r.getObject(1, Long.class),
                    r.getLong(2),
                    r.getString(3),
                    r.getLong(4),
                    r.getTimestamp(5) == null ? null : r.getTimestamp(5).toInstant()),
            document);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private boolean active(Row row, long document, Instant time) {
    if (row == null
        || row.holder() == null
        || row.hash() == null
        || row.expires() == null
        || !time.isBefore(row.expires())) return false;
    var users =
        jdbc.query(
            "SELECT username FROM app_user WHERE id=? AND enabled=TRUE AND"
                + " must_change_password=FALSE AND auth_version=?",
            (r, i) -> r.getString(1),
            row.holder(),
            row.authVersion());
    if (users.isEmpty()) return false;
    try {
      writer(users.getFirst(), document);
      return true;
    } catch (ApiException revoked) {
      return false;
    }
  }

  private String holderName(long id) {
    return jdbc.queryForObject("SELECT display_name FROM app_user WHERE id=?", String.class, id);
  }

  private State state(Row row, boolean active, long user, Instant time) {
    return new State(
        active,
        active && row.holder() == user,
        active ? row.holder() : null,
        active ? holderName(row.holder()) : null,
        active ? row.expires() : null,
        row == null ? 0 : row.fence(),
        time);
  }

  private String hash(String token) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(token.getBytes(StandardCharsets.US_ASCII)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private boolean matches(Row row, AccountService.Account actor, Proof proof) {
    return row != null
        && row.holder() != null
        && row.holder() == actor.id()
        && row.authVersion() == actor.authVersion()
        && row.fence() == proof.fence()
        && row.hash() != null
        && MessageDigest.isEqual(
            row.hash().getBytes(StandardCharsets.US_ASCII),
            hash(proof.token()).getBytes(StandardCharsets.US_ASCII));
  }

  private ApiException lost() {
    return new ApiException(409, "编辑占用已失效或正由其他窗口持有，请刷新占用状态后重试");
  }

  public State get(String actor, long document) {
    var account = writer(actor, document);
    var row = row(document);
    var time = now();
    return state(row, active(row, document, time), account.id(), time);
  }

  public Granted acquire(String actor, long document) {
    var account = writer(actor, document);
    var previous = row(document);
    var time = now();
    if (active(previous, document, time)) throw lost();
    if (previous != null && previous.fence() == Long.MAX_VALUE)
      throw new ApiException(409, "编辑围栏已达到上限，请联系管理员");
    long fence = previous == null ? 1 : previous.fence() + 1;
    byte[] secret = new byte[32];
    random.nextBytes(secret);
    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    Instant expires = time.plusSeconds(300);
    if (previous == null)
      jdbc.update(
          "INSERT INTO"
              + " document_edit_lease(document_id,holder_id,holder_auth_version,token_hash,fence,expires_at)"
              + " VALUES (?,?,?,?,?,?)",
          document,
          account.id(),
          account.authVersion(),
          hash(token),
          fence,
          Timestamp.from(expires));
    else
      jdbc.update(
          "UPDATE document_edit_lease SET"
              + " holder_id=?,holder_auth_version=?,token_hash=?,fence=?,expires_at=? WHERE"
              + " document_id=?",
          account.id(),
          account.authVersion(),
          hash(token),
          fence,
          Timestamp.from(expires),
          document);
    audit.record(actor, "DOCUMENT_EDIT_LEASE_ACQUIRED", "DOCUMENT", document);
    return new Granted(
        true, true, account.id(), account.displayName(), expires, fence, time, token);
  }

  public State renew(String actor, long document, Proof proof) {
    validate(proof);
    var account = writer(actor, document);
    var row = row(document);
    var time = now();
    if (!active(row, document, time) || !matches(row, account, proof)) throw lost();
    Instant expires = time.plusSeconds(300);
    jdbc.update(
        "UPDATE document_edit_lease SET expires_at=? WHERE document_id=?",
        Timestamp.from(expires),
        document);
    return state(
        new Row(row.holder(), row.authVersion(), row.hash(), row.fence(), expires),
        true,
        account.id(),
        time);
  }

  public void release(String actor, long document, Proof proof) {
    validate(proof);
    var account = writer(actor, document);
    var row = row(document);
    var time = now();
    if (!active(row, document, time) || !matches(row, account, proof)) throw lost();
    jdbc.update(
        "UPDATE document_edit_lease SET"
            + " holder_id=NULL,holder_auth_version=NULL,token_hash=NULL,expires_at=NULL WHERE"
            + " document_id=?",
        document);
    audit.record(actor, "DOCUMENT_EDIT_LEASE_RELEASED", "DOCUMENT", document);
  }

  /** Existing callers may omit proof only while no effective lease is active. */
  public void checkWrite(String actor, long document, Proof proof) {
    var account = writer(actor, document);
    var row = row(document);
    var time = now();
    boolean active = active(row, document, time);
    if (proof == null) {
      if (active) throw lost();
      return;
    }
    validate(proof);
    if (!active || !matches(row, account, proof)) throw lost();
  }
}
