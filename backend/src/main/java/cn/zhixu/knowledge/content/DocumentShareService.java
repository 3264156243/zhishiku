package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class DocumentShareService {
  public record Share(
      String id, String recipient, Instant createdAt, Instant expiresAt, Instant revokedAt) {}

  public record Created(String token, Instant expiresAt) {}

  public record Preview(
      String title, String content, Instant expiresAt, Instant serverTime, long documentVersion) {}

  public record Status(long documentVersion) {}

  private record Authorized(Link link, ContentRepository.Document document) {}

  private record Link(
      String id, long document, long creator, long recipient, Instant expiresAt, boolean revoked) {}

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
  private static final int ACTIVE_LIMIT = 100;
  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final Clock clock;

  public DocumentShareService(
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

  public List<Share> list(String actor, long document) {
    var account = accounts.require(actor);
    var target = managementTarget(account, document);
    return jdbc.query(
        """
        SELECT s.id,u.username,s.created_at,s.expires_at,s.revoked_at
        FROM document_share s JOIN app_user u ON u.id=s.recipient_id
        WHERE s.document_id=? AND (?=TRUE OR s.creator_id=?)
        ORDER BY CASE WHEN s.revoked_at IS NULL AND s.expires_at>? THEN 0 ELSE 1 END,
                 s.created_at DESC,s.id DESC LIMIT 100
        """,
        (r, index) ->
            new Share(
                r.getString(1),
                r.getString(2),
                r.getTimestamp(3).toInstant(),
                r.getTimestamp(4).toInstant(),
                r.getTimestamp(5) == null ? null : r.getTimestamp(5).toInstant()),
        document,
        isOwner(target, account.id()),
        account.id(),
        Timestamp.from(clock.instant()));
  }

  public Created create(String actor, long document, String recipient, int minutes) {
    var account = accounts.require(actor);
    var target = managementTarget(account, document);
    content.requireShareableLibrary(target.libraryId());
    if (minutes < 1 || minutes > 10080) throw new ApiException(400, "有效期须为 1 分钟至 7 天");
    var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    requireActive(target, now);
    var recipientIds =
        jdbc.query(
            "SELECT id FROM app_user WHERE username=? AND id<>? AND enabled=TRUE AND"
                + " must_change_password=FALSE",
            (row, index) -> row.getLong(1),
            recipient,
            account.id());
    if (recipientIds.isEmpty()) throw ApiException.hidden();
    long recipientId = recipientIds.getFirst();
    content.requireReadable(document, recipientId);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_share WHERE document_id=? AND revoked_at IS NULL AND"
                + " expires_at>?",
            Long.class,
            document,
            Timestamp.from(now))
        >= ACTIVE_LIMIT) {
      throw new ApiException(409, "此资料已有 100 个有效链接，请先撤销旧链接");
    }
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    String id = UUID.randomUUID().toString().replace("-", "");
    Instant expires = now.plus(minutes, ChronoUnit.MINUTES);
    jdbc.update(
        """
        INSERT INTO document_share(id,token_hash,document_id,creator_id,recipient_id,created_at,expires_at)
        VALUES (?,?,?,?,?,?,?)
        """,
        id,
        digest(token),
        document,
        account.id(),
        recipientId,
        Timestamp.from(now),
        Timestamp.from(expires));
    audit.record(actor, "DOCUMENT_SHARE_CREATED", "DOCUMENT_SHARE", id);
    return new Created(token, expires);
  }

  public void revoke(String actor, long document, String id) {
    var account = accounts.require(actor);
    var target = managementTarget(account, document);
    var ids =
        jdbc.query(
            "SELECT id FROM document_share WHERE id=? AND document_id=? AND (?=TRUE OR"
                + " creator_id=?)",
            (row, index) -> row.getString(1),
            id,
            document,
            isOwner(target, account.id()),
            account.id());
    if (ids.isEmpty()) throw ApiException.hidden();
    if (jdbc.update(
            "UPDATE document_share SET revoked_at=? WHERE id=? AND revoked_at IS NULL",
            Timestamp.from(clock.instant()),
            id)
        == 1) {
      audit.record(actor, "DOCUMENT_SHARE_REVOKED", "DOCUMENT_SHARE", id);
    }
  }

  public Preview resolve(String actor, String token) {
    var authorized = authorized(actor, token);
    var link = authorized.link();
    var body = content.document(link.document());
    // Body assembly can span multiple queries. Recheck time and both accounts before delivery.
    Instant now = clock.instant();
    requireAccess(link, authorized.document(), now);
    audit.record(actor, "DOCUMENT_SHARE_OPENED", "DOCUMENT_SHARE", link.id());
    return new Preview(body.title(), body.content(), link.expiresAt(), now, body.version());
  }

  public Status status(String actor, String token) {
    return new Status(authorized(actor, token).document().version());
  }

  private Authorized authorized(String actor, String token) {
    if (token == null || !TOKEN.matcher(token).matches()) throw ApiException.hidden();
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.hidden();
    String hash = digest(token);
    var initial = find(hash, account.id());
    var target = lockDocument(initial.document());
    var link = find(hash, account.id());
    requireAccess(link, target, clock.instant());
    return new Authorized(link, target);
  }

  private ContentRepository.Document managementTarget(AccountService.Account account, long id) {
    if (account.mustChangePassword()) throw ApiException.hidden();
    var target = lockDocument(id);
    content.requireReadable(id, account.id());
    if (target.authorId() != account.id() && !isOwner(target, account.id())) {
      throw ApiException.hidden();
    }
    return target;
  }

  private boolean isOwner(ContentRepository.Document target, long account) {
    return content.canManage(target.libraryId(), account);
  }

  private ContentRepository.Document lockDocument(long id) {
    var initial = content.metadata(id);
    content.lock(initial.libraryId());
    return content.metadata(id);
  }

  private Link find(String hash, long recipient) {
    return jdbc
        .query(
            """
            SELECT id,document_id,creator_id,recipient_id,expires_at,revoked_at
            FROM document_share WHERE token_hash=? AND recipient_id=?
            """,
            (r, index) ->
                new Link(
                    r.getString(1),
                    r.getLong(2),
                    r.getLong(3),
                    r.getLong(4),
                    r.getTimestamp(5).toInstant(),
                    r.getTimestamp(6) != null),
            hash,
            recipient)
        .stream()
        .findFirst()
        .orElseThrow(ApiException::hidden);
  }

  private void requireAccess(Link link, ContentRepository.Document target, Instant now) {
    if (link.revoked() || !now.isBefore(link.expiresAt())) throw ApiException.hidden();
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM app_user WHERE id IN (?,?) AND enabled=TRUE AND"
                + " must_change_password=FALSE",
            Long.class,
            link.creator(),
            link.recipient())
        != 2L) throw ApiException.hidden();
    content.requireReadable(target.id(), link.creator());
    content.requireReadable(target.id(), link.recipient());
    requireActive(target, now);
  }

  private void requireActive(ContentRepository.Document d, Instant asOf) {
    if (d.deletedAt() != null || !"PUBLISHED".equals(d.status()) || !"READY".equals(d.parseState()))
      throw ApiException.hidden();
    var now = LocalDateTime.ofInstant(asOf, ZoneOffset.UTC);
    if (!Boolean.TRUE.equals(
        jdbc.queryForObject(
            DocumentValiditySql.forDocument()
                + "SELECT CASE WHEN "
                + DocumentValiditySql.active("d", "m", "?")
                + " THEN TRUE ELSE FALSE END FROM knowledge_document d"
                + " LEFT JOIN document_metadata m ON m.document_id=d.id WHERE d.id=?",
            Boolean.class,
            d.id(),
            now,
            now,
            now,
            now,
            d.id()))) throw ApiException.hidden();
  }

  private static String digest(String token) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(token.getBytes(StandardCharsets.US_ASCII)));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }
}
