package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import java.sql.Timestamp;
import java.time.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class PurgeLedgerStatusService {
  public record Status(
      String state,
      int attempts,
      String lastCode,
      Instant syncedAt,
      Instant nextAttemptAt,
      boolean workerOnline) {}

  private final JdbcTemplate jdbc;
  private final DocumentPurgeService purges;
  private final AuditService audit;
  private final Clock clock;

  public PurgeLedgerStatusService(
      JdbcTemplate jdbc, DocumentPurgeService purges, AuditService audit, Clock clock) {
    this.jdbc = jdbc;
    this.purges = purges;
    this.audit = audit;
    this.clock = clock;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Status status(String actor, long document) {
    purges.receipt(actor, document);
    var rows =
        jdbc.query(
            "SELECT state,attempts,last_code,synced_at,next_attempt_at FROM purge_ledger_outbox"
                + " WHERE document_id=?",
            (r, i) ->
                new Status(
                    r.getString(1),
                    r.getInt(2),
                    r.getString(3),
                    instant(r.getTimestamp(4)),
                    instant(r.getTimestamp(5)),
                    online()),
            document);
    // A legacy/missing outbox is never reported as synchronized.
    return rows.isEmpty()
        ? new Status("PENDING", 0, "UNTRACKED", null, null, online())
        : rows.getFirst();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Status retry(String actor, long document) {
    var state = status(actor, document);
    if ("SYNCED".equals(state.state())) return state;
    var now = Instant.now(clock);
    int changed =
        jdbc.update(
            "UPDATE purge_ledger_outbox SET next_attempt_at=?,retry_requested_at=? WHERE"
                + " document_id=? AND state='PENDING' AND (retry_requested_at IS NULL OR"
                + " retry_requested_at<=?)",
            Timestamp.from(now),
            Timestamp.from(now),
            document,
            Timestamp.from(now.minusSeconds(60)));
    if (changed != 1) throw new ApiException(409, "已申请重试，请稍后核对同步状态");
    audit.record(actor, "PURGE_LEDGER_RETRY_REQUESTED", "DOCUMENT", document);
    return status(actor, document);
  }

  private boolean online() {
    var seen =
        jdbc.queryForObject(
            "SELECT CASE WHEN last_code IS NULL THEN last_seen_at ELSE NULL END FROM"
                + " purge_ledger_worker_state WHERE id=1",
            Timestamp.class);
    return seen != null && !seen.toInstant().isBefore(Instant.now(clock).minusSeconds(60));
  }

  private static Instant instant(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toInstant();
  }
}
