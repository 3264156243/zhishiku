package cn.zhixu.knowledge.integration;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.identity.AccountService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class WebhookService {
  public enum Kind {
    DOCUMENT_PARSE_SUCCEEDED,
    DOCUMENT_PARSE_FAILED,
    DOCUMENT_APPROVED,
    DOCUMENT_REJECTED,
    CONNECTOR_SYNC_COMPLETED,
    CONNECTOR_SYNC_FAILED
  }

  public record Subscription(boolean configured, boolean enabled, boolean active, long version) {}

  public record Delivery(
      String eventId,
      String type,
      Instant occurredAt,
      String state,
      int attempts,
      int totalAttempts,
      int manualRetries,
      Instant nextAttemptAt,
      Integer lastHttpStatus) {}

  record Lease(long id, long libraryId, String token, Delivery event) {}

  private static final int MAX_ATTEMPTS = 4;
  private static final int MAX_MANUAL_RETRIES = 3;
  private static final List<Long> BACKOFF = List.of(5L, 30L, 120L);
  private static final String DUE =
      "((state IN ('QUEUED','RETRY_WAIT') AND next_attempt_at<=?)"
          + " OR (state='RUNNING' AND lease_until<=?))";
  private static final String SUBSCRIBED =
      """
      FROM webhook_subscription s
      JOIN knowledge_library l ON l.id=s.library_id
      JOIN app_user u ON u.id=s.authorizing_user_id
      JOIN library_member m ON m.library_id=l.id AND m.user_id=u.id
      WHERE s.enabled=TRUE AND s.target_fingerprint=?
        AND l.state='ACTIVE' AND u.enabled=TRUE AND u.must_change_password=FALSE
        AND u.system_role='ADMIN' AND u.auth_version=s.account_version
        AND (m.member_role='OWNER' OR COALESCE(m.can_manage,FALSE))
      """;
  private static final String DOCUMENT_ELIGIBLE =
      """
      SELECT 1 FROM knowledge_document d WHERE d.library_id=s.library_id
        AND d.restricted=FALSE AND d.deleted_at IS NULL
        AND NOT EXISTS (SELECT 1 FROM document_provenance_library x WHERE x.document_id=d.id)
        AND NOT EXISTS (SELECT 1 FROM document_provenance_source x WHERE x.document_id=d.id)
      """;

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final WebhookTransport transport;
  private final Clock clock;

  public WebhookService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      AuditService audit,
      WebhookTransport transport,
      Clock clock) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
    this.transport = transport;
    this.clock = clock;
  }

  private AccountService.Account manage(String actor, long library) {
    if (library < 1) throw new ApiException(400, "知识库标识需为正整数");
    var account = accounts.require(actor);
    if (!"ADMIN".equals(account.systemRole()) || account.mustChangePassword())
      throw ApiException.forbidden();
    content.lock(library);
    if (!content.permissions(library, account.id()).contains("MANAGE"))
      throw ApiException.forbidden();
    return account;
  }

  private Subscription subscription(long library) {
    var rows =
        jdbc.query(
            """
            SELECT s.version,s.enabled,s.target_fingerprint,
              l.state='ACTIVE' AND u.enabled=TRUE AND u.must_change_password=FALSE
                AND u.system_role='ADMIN' AND u.auth_version=s.account_version
                AND EXISTS (SELECT 1 FROM library_member m
                  WHERE m.library_id=s.library_id AND m.user_id=u.id AND (m.member_role='OWNER' OR COALESCE(m.can_manage,FALSE))) AS allowed
            FROM webhook_subscription s JOIN knowledge_library l ON l.id=s.library_id
            LEFT JOIN app_user u ON u.id=s.authorizing_user_id WHERE s.library_id=?
            """,
            (r, i) ->
                new Subscription(
                    transport.configured(),
                    r.getBoolean("enabled"),
                    r.getBoolean("allowed")
                        && r.getBoolean("enabled")
                        && transport.configured()
                        && r.getString("target_fingerprint").equals(transport.fingerprint()),
                    r.getLong("version")),
            library);
    return rows.isEmpty()
        ? new Subscription(transport.configured(), false, false, 0)
        : rows.getFirst();
  }

  public Subscription subscription(String actor, long library) {
    manage(actor, library);
    return subscription(library);
  }

  public Subscription configure(String actor, long library, boolean enabled, long version) {
    var account = manage(actor, library);
    if (enabled) content.requireShareableLibrary(library);
    var current = subscription(library);
    if (current.version() != version) throw ApiException.conflict();
    if (enabled) {
      if (!transport.configured()) throw new ApiException(409, "请先完成服务端回调地址和密钥配置");
      content.requireWritable(library);
    }
    if (!enabled && version == 0) return current;
    if (version == 0) {
      jdbc.update(
          "INSERT INTO webhook_subscription(library_id,enabled,version,target_fingerprint,"
              + "authorizing_user_id,account_version) VALUES (?,?,1,?,?,?)",
          library,
          enabled,
          transport.fingerprint(),
          account.id(),
          account.authVersion());
    } else if (enabled) {
      jdbc.update(
          "UPDATE webhook_subscription SET enabled=TRUE,version=version+1,target_fingerprint=?,"
              + "authorizing_user_id=?,account_version=? WHERE library_id=?",
          transport.fingerprint(),
          account.id(),
          account.authVersion(),
          library);
    } else {
      jdbc.update(
          "UPDATE webhook_subscription SET enabled=FALSE,version=version+1 WHERE library_id=?",
          library);
    }
    // Only queued deliveries are cancelled here. A network request already started may finish.
    jdbc.update(
        "UPDATE webhook_delivery SET state='CANCELLED' WHERE library_id=? AND state IN"
            + " ('QUEUED','RETRY_WAIT')",
        library);
    audit.record(actor, enabled ? "WEBHOOK_ENABLED" : "WEBHOOK_DISABLED", "LIBRARY", library);
    return subscription(library);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void enqueue(long library, long document, Kind event) {
    if (!transport.configured()) return;
    var now = Timestamp.from(clock.instant());
    jdbc.update(
        "INSERT INTO"
            + " webhook_delivery(event_id,library_id,document_id,subscription_version,event_type,occurred_at,state,next_attempt_at)"
            + " SELECT ?,s.library_id,?,s.version,?,?,'QUEUED',? "
            + SUBSCRIBED
            + " AND s.library_id=? AND EXISTS ("
            + DOCUMENT_ELIGIBLE
            + " AND d.id=?)",
        UUID.randomUUID().toString(),
        document,
        event.name(),
        now,
        now,
        transport.fingerprint(),
        library,
        document);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void enqueueSync(long library) {
    enqueueConnectorEvent(library, Kind.CONNECTOR_SYNC_COMPLETED);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void enqueueSyncFailed(long library) {
    enqueueConnectorEvent(library, Kind.CONNECTOR_SYNC_FAILED);
  }

  private void enqueueConnectorEvent(long library, Kind event) {
    if (!transport.configured()) return;
    var now = Timestamp.from(clock.instant());
    jdbc.update(
        "INSERT INTO"
            + " webhook_delivery(event_id,library_id,subscription_version,event_type,occurred_at,state,next_attempt_at)"
            + " SELECT ?,s.library_id,s.version,?,?,'QUEUED',? "
            + SUBSCRIBED
            + " AND s.library_id=?",
        UUID.randomUUID().toString(),
        event.name(),
        now,
        now,
        transport.fingerprint(),
        library);
  }

  private Delivery row(ResultSet r, int index) throws SQLException {
    return new Delivery(
        r.getString("event_id"),
        r.getString("event_type"),
        r.getTimestamp("occurred_at").toInstant(),
        r.getString("state"),
        r.getInt("attempts"),
        r.getInt("total_attempts"),
        r.getInt("manual_retries"),
        r.getTimestamp("next_attempt_at").toInstant(),
        r.getObject("last_http_status", Integer.class));
  }

  public List<Delivery> recent(String actor, long library) {
    manage(actor, library);
    return jdbc.query(
        "SELECT * FROM webhook_delivery WHERE library_id=? ORDER BY id DESC LIMIT 100",
        this::row,
        library);
  }

  private boolean authorized(long id) {
    if (!transport.configured()) return false;
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM webhook_delivery w WHERE w.id=? AND EXISTS (SELECT 1 "
                + SUBSCRIBED
                + " AND s.library_id=w.library_id AND s.version=w.subscription_version AND"
                + " ((w.document_id IS NULL AND w.event_type IN"
                + " ('CONNECTOR_SYNC_COMPLETED','CONNECTOR_SYNC_FAILED'))"
                + " OR EXISTS ("
                + DOCUMENT_ELIGIBLE
                + " AND d.id=w.document_id)))",
            Long.class,
            id,
            transport.fingerprint())
        == 1;
  }

  public void retry(String actor, long library, UUID eventId) {
    manage(actor, library);
    var ids =
        jdbc.query(
            "SELECT id FROM webhook_delivery WHERE library_id=? AND event_id=?",
            (r, n) -> r.getLong(1),
            library,
            eventId.toString());
    if (ids.isEmpty()) throw ApiException.hidden();
    long id = ids.getFirst();
    if (!authorized(id)) throw new ApiException(409, "订阅或资料授权已变更，此事件不能重投");
    if (jdbc.update(
            "UPDATE webhook_delivery SET"
                + " state='QUEUED',attempts=0,manual_retries=manual_retries+1,last_http_status=NULL,next_attempt_at=?"
                + " WHERE id=? AND state='FAILED' AND manual_retries<?",
            Timestamp.from(clock.instant()),
            id,
            MAX_MANUAL_RETRIES)
        != 1) throw new ApiException(409, "仅可重投失败事件，每个事件最多手动重投3次");
    audit.record(actor, "WEBHOOK_RETRIED", "WEBHOOK_EVENT", eventId.toString());
  }

  public Lease claim() {
    if (!transport.configured()) return null;
    var now = clock.instant();
    var at = Timestamp.from(now);
    var candidates =
        jdbc.query(
            "SELECT id,library_id FROM webhook_delivery WHERE " + DUE + " ORDER BY id LIMIT 1",
            (r, i) -> new long[] {r.getLong(1), r.getLong(2)},
            at,
            at);
    if (candidates.isEmpty()) return null;
    long[] candidate = candidates.getFirst();
    long id = candidate[0], library = candidate[1];
    content.lock(library);
    if (!authorized(id)) {
      jdbc.update(
          "UPDATE webhook_delivery SET state='CANCELLED',lease_token=NULL,lease_until=NULL WHERE"
              + " id=? AND "
              + DUE,
          id,
          at,
          at);
      return null;
    }
    String token = UUID.randomUUID().toString();
    if (jdbc.update(
            "UPDATE webhook_delivery SET"
                + " state='RUNNING',attempts=attempts+1,total_attempts=total_attempts+1,lease_token=?,lease_until=?"
                + " WHERE id=? AND attempts<? AND "
                + DUE,
            token,
            Timestamp.from(now.plusSeconds(30)),
            id,
            MAX_ATTEMPTS,
            at,
            at)
        != 1) {
      jdbc.update(
          "UPDATE webhook_delivery SET state='FAILED',lease_token=NULL,lease_until=NULL WHERE id=?"
              + " AND attempts>=? AND "
              + DUE,
          id,
          MAX_ATTEMPTS,
          at,
          at);
      return null;
    }
    var event = jdbc.query("SELECT * FROM webhook_delivery WHERE id=?", this::row, id).getFirst();
    return new Lease(id, library, token, event);
  }

  public boolean admit(Lease lease) {
    content.lock(lease.libraryId());
    if (!authorized(lease.id())) {
      settle(lease, "CANCELLED", null, 0);
      return false;
    }
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM webhook_delivery WHERE id=? AND state='RUNNING' AND lease_token=?"
                + " AND lease_until>?",
            Long.class,
            lease.id(),
            lease.token(),
            Timestamp.from(clock.instant()))
        == 1;
  }

  public void complete(Lease lease, Integer status) {
    if (status != null && status >= 200 && status < 300) {
      settle(lease, "SUCCEEDED", status, 0);
    } else if ((status == null || status == 429 || status >= 500)
        && lease.event().attempts() < MAX_ATTEMPTS) {
      settle(lease, "RETRY_WAIT", status, BACKOFF.get(lease.event().attempts() - 1));
    } else {
      settle(lease, "FAILED", status, 0);
    }
  }

  private void settle(Lease lease, String state, Integer status, long delay) {
    jdbc.update(
        "UPDATE webhook_delivery SET state=?,last_http_status=?,lease_token=NULL,lease_until=NULL,"
            + "next_attempt_at=? WHERE id=? AND state='RUNNING' AND lease_token=?",
        state,
        status,
        Timestamp.from(clock.instant().plusSeconds(delay)),
        lease.id(),
        lease.token());
  }
}
