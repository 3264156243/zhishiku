package cn.zhixu.knowledge.notification;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.DocumentAccessSql;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Creates bounded, idempotent in-app delivery receipts independently of page reads. */
@Service
public class GovernanceDeliveryService {
  public record Cursor(long lastLibraryId, long version) {}

  private record Candidate(long document, Instant expiresAt, String stage) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final ReminderPolicyService policies;
  private final AuditService audit;
  private final Clock clock;

  public GovernanceDeliveryService(
      JdbcTemplate jdbc,
      ContentRepository content,
      ReminderPolicyService policies,
      AuditService audit,
      Clock clock) {
    this.jdbc = jdbc;
    this.content = content;
    this.policies = policies;
    this.audit = audit;
    this.clock = clock;
  }

  public Cursor cursor() {
    return jdbc.queryForObject(
        "SELECT last_library_id,version FROM governance_delivery_cursor WHERE id=1",
        (r, i) -> new Cursor(r.getLong(1), r.getLong(2)));
  }

  public List<Long> nextLibraries(Cursor cursor, int limit) {
    if (limit < 1 || limit > 100)
      throw new IllegalArgumentException("Library batch must be 1..100");
    return jdbc.query(
        "SELECT id FROM knowledge_library WHERE id>? ORDER BY id LIMIT ?",
        (r, i) -> r.getLong(1),
        cursor.lastLibraryId(),
        limit);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public boolean advance(Cursor expected, long library) {
    if (library < 0) throw new IllegalArgumentException("Invalid library cursor");
    return jdbc.update(
            "UPDATE governance_delivery_cursor SET last_library_id=?,version=version+1 WHERE id=1"
                + " AND version=? AND last_library_id=?",
            library,
            expected.version(),
            expected.lastLibraryId())
        == 1;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public int deliver(long library, int maximum) {
    if (maximum < 1 || maximum > 500)
      throw new IllegalArgumentException("Document batch must be 1..500");
    content.lock(library);
    var owners =
        jdbc.query(
            "SELECT l.owner_id FROM knowledge_library l JOIN library_member m ON m.library_id=l.id"
                + " AND m.user_id=l.owner_id JOIN app_user u ON u.id=l.owner_id WHERE l.id=? AND"
                + " l.state<>'DELETED' AND m.member_role='OWNER' AND u.enabled=TRUE AND"
                + " u.must_change_password=FALSE",
            (r, i) -> r.getLong(1),
            library);
    if (owners.isEmpty()) return 0;
    long owner = owners.getFirst();
    var policy = policies.windows(List.of(library)).getFirst();
    if (!policy.enabled()) return 0;
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    var asOf = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
    var cutoff =
        LocalDateTime.ofInstant(now.plus(Duration.ofDays(policy.advanceDays())), ZoneOffset.UTC);
    String stage = "CASE WHEN dm.expires_at<=? THEN 'EXPIRED' ELSE 'DUE_SOON' END";
    var rows =
        jdbc.query(
            "SELECT d.id,dm.expires_at,"
                + stage
                + " AS delivery_stage FROM knowledge_document d JOIN document_metadata dm ON"
                + " dm.document_id=d.id JOIN library_member m ON m.library_id=d.library_id AND"
                + " m.user_id=? WHERE d.library_id=? AND d.status='PUBLISHED' AND"
                + " d.parse_state='READY' AND d.deleted_at IS NULL AND dm.expires_at IS NOT NULL"
                + " AND dm.expires_at<=? AND "
                + DocumentAccessSql.allowed("d", "m.user_id")
                + " AND NOT EXISTS (SELECT 1 FROM governance_notice_delivery n WHERE"
                + " n.document_id=d.id AND n.user_id=m.user_id AND n.expires_at=dm.expires_at AND"
                + " n.stage="
                + stage
                + ") AND NOT EXISTS (SELECT 1 FROM governance_todo_acknowledgement a WHERE"
                + " a.document_id=d.id AND a.user_id=m.user_id AND a.expires_at=dm.expires_at AND"
                + " a.stage="
                + stage
                + ")"
                + " ORDER BY dm.expires_at,d.id LIMIT ?",
            (r, i) ->
                new Candidate(
                    r.getLong(1),
                    r.getObject(2, LocalDateTime.class).toInstant(ZoneOffset.UTC),
                    r.getString(3)),
            asOf,
            owner,
            library,
            cutoff,
            asOf,
            asOf,
            maximum);
    for (var item : rows) {
      jdbc.update(
          "INSERT INTO"
              + " governance_notice_delivery(document_id,user_id,expires_at,stage,delivered_at)"
              + " VALUES (?,?,?,?,?)",
          item.document(),
          owner,
          LocalDateTime.ofInstant(item.expiresAt(), ZoneOffset.UTC),
          item.stage(),
          Timestamp.from(now));
      audit.record("system:governance", "GOVERNANCE_NOTICE_DELIVERED", "DOCUMENT", item.document());
    }
    return rows.size();
  }
}
