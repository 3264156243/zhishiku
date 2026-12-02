package cn.zhixu.knowledge.notification;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.DocumentAccessSql;
import cn.zhixu.knowledge.identity.AccountService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Live, authorized governance inbox. Acknowledgement never changes a document's validity. */
@Service
public class GovernanceTodoService {
  public record Item(
      long documentId,
      long libraryId,
      String libraryName,
      String title,
      Instant expiresAt,
      String stage,
      boolean acknowledged,
      Instant acknowledgedAt,
      Instant deliveredAt) {}

  public record Result(Instant asOf, long total, int page, int size, List<Item> items) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final Clock clock;
  private final ReminderPolicyService policies;

  public GovernanceTodoService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      AuditService audit,
      Clock clock,
      ReminderPolicyService policies) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
    this.clock = clock;
    this.policies = policies;
  }

  private long user(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    return account.id();
  }

  private static LocalDateTime utc(Instant value) {
    return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
  }

  private static String stage(Instant expiry, Instant asOf, ReminderPolicyService.Window policy) {
    if (!policy.enabled()) return null;
    if (!asOf.isBefore(expiry)) return "EXPIRED";
    return policy.advanceDays() > 0
            && !expiry.isAfter(asOf.plus(Duration.ofDays(policy.advanceDays())))
        ? "DUE_SOON"
        : null;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Result list(String actor, String state, int page, int size) {
    long user = user(actor);
    if (!List.of("pending", "acknowledged", "all").contains(state))
      throw new ApiException(400, "不支持的待办筛选状态");
    if (page < 0 || size < 1 || size > 50) throw new ApiException(400, "页码不能小于0，每页数量需在1至50之间");
    var libraries =
        jdbc.query(
            "SELECT l.id FROM knowledge_library l JOIN library_member m ON m.library_id=l.id"
                + " WHERE l.owner_id=? AND m.user_id=? AND m.member_role='OWNER'"
                + " AND l.state<>'DELETED' ORDER BY l.id",
            (row, index) -> row.getLong(1),
            user,
            user);
    for (long library : libraries) content.lock(library);
    user(actor);
    Instant asOf = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    if (libraries.isEmpty()) return new Result(asOf, 0, page, size, List.of());
    var windows =
        policies.windows(libraries).stream().filter(ReminderPolicyService.Window::enabled).toList();
    if (windows.isEmpty()) {
      user(actor);
      return new Result(asOf, 0, page, size, List.of());
    }
    String cutoff = "CASE l.id " + "WHEN ? THEN ? ".repeat(windows.size()) + "END";
    // Limit the query to the libraries locked above. Recheck ownership after acquiring locks.
    String joins =
        """
        FROM knowledge_document d
        JOIN knowledge_library l ON l.id=d.library_id
        JOIN library_member m ON m.library_id=l.id AND m.user_id=?
        JOIN document_metadata dm ON dm.document_id=d.id
        LEFT JOIN governance_todo_acknowledgement a ON a.document_id=d.id AND a.user_id=m.user_id
          AND a.expires_at=dm.expires_at
          AND a.stage=CASE WHEN dm.expires_at<=? THEN 'EXPIRED' ELSE 'DUE_SOON' END
        LEFT JOIN governance_notice_delivery n ON n.document_id=d.id AND n.user_id=m.user_id
          AND n.expires_at=dm.expires_at
          AND n.stage=CASE WHEN dm.expires_at<=? THEN 'EXPIRED' ELSE 'DUE_SOON' END
        WHERE l.owner_id=m.user_id AND m.member_role='OWNER' AND l.state<>'DELETED'
          AND d.status='PUBLISHED' AND d.parse_state='READY' AND d.deleted_at IS NULL
          AND dm.expires_at<=
        """
            + cutoff
            + " AND l.id IN ("
            + String.join(",", Collections.nCopies(libraries.size(), "?"))
            + ") AND "
            + DocumentAccessSql.allowed("d", "m.user_id")
            + switch (state) {
              case "pending" -> " AND a.user_id IS NULL";
              case "acknowledged" -> " AND a.user_id IS NOT NULL";
              default -> "";
            };
    List<Object> args = new ArrayList<>(List.of(user, utc(asOf), utc(asOf)));
    for (var window : windows) {
      args.add(window.libraryId());
      args.add(utc(asOf.plus(Duration.ofDays(window.advanceDays()))));
    }
    args.addAll(libraries);
    long total = jdbc.queryForObject("SELECT COUNT(*) " + joins, Long.class, args.toArray());
    List<Object> pageArgs = new ArrayList<>();
    pageArgs.add(utc(asOf));
    pageArgs.addAll(args);
    pageArgs.add(size);
    pageArgs.add((long) page * size);
    var items =
        jdbc.query(
            "SELECT d.id,l.id AS library_id,l.name AS library_name,d.title,dm.expires_at,"
                + "CASE WHEN dm.expires_at<=? THEN 'EXPIRED' ELSE 'DUE_SOON' END AS stage,"
                + "a.acknowledged_at,n.delivered_at "
                + joins
                + " ORDER BY dm.expires_at ASC,d.id DESC LIMIT ? OFFSET ?",
            (row, index) -> {
              Timestamp acknowledgedAt = row.getTimestamp("acknowledged_at");
              return new Item(
                  row.getLong("id"),
                  row.getLong("library_id"),
                  row.getString("library_name"),
                  row.getString("title"),
                  row.getObject("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                  row.getString("stage"),
                  acknowledgedAt != null,
                  acknowledgedAt == null ? null : acknowledgedAt.toInstant(),
                  row.getTimestamp("delivered_at") == null
                      ? null
                      : row.getTimestamp("delivered_at").toInstant());
            },
            pageArgs.toArray());
    user(actor);
    return new Result(asOf, total, page, size, items);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void acknowledge(String actor, long document, Instant expiresAt, String expectedStage) {
    long user = user(actor);
    var target = content.metadata(document);
    content.lock(target.libraryId());
    user(actor);
    content.requireReadable(document, user);
    if (!content.role(target.libraryId(), user).equals("OWNER")
        || jdbc.queryForObject(
                "SELECT owner_id FROM knowledge_library WHERE id=?", Long.class, target.libraryId())
            != user) throw ApiException.hidden();
    var expiries =
        jdbc.query(
            "SELECT dm.expires_at FROM document_metadata dm JOIN knowledge_document d ON"
                + " d.id=dm.document_id WHERE d.id=? AND d.status='PUBLISHED' AND"
                + " d.parse_state='READY' AND d.deleted_at IS NULL AND dm.expires_at IS NOT NULL",
            (row, index) -> row.getObject(1, LocalDateTime.class).toInstant(ZoneOffset.UTC),
            document);
    if (expiries.isEmpty()) throw ApiException.conflict();
    Instant current = expiries.getFirst();
    Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    var window = policies.windows(List.of(target.libraryId())).getFirst();
    String currentStage = stage(current, now, window);
    if (expiresAt == null
        || !current.equals(expiresAt)
        || currentStage == null
        || !currentStage.equals(expectedStage)) throw ApiException.conflict();
    long existing =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM governance_todo_acknowledgement"
                + " WHERE user_id=? AND document_id=? AND expires_at=? AND stage=?",
            Long.class,
            user,
            document,
            utc(current),
            currentStage);
    if (existing == 0) {
      jdbc.update(
          "INSERT INTO governance_todo_acknowledgement"
              + "(user_id,document_id,expires_at,stage,acknowledged_at) VALUES (?,?,?,?,?)",
          user,
          document,
          utc(current),
          currentStage,
          Timestamp.from(now));
      audit.record(actor, "GOVERNANCE_TODO_ACKNOWLEDGED", "DOCUMENT", document);
    }
    user(actor);
  }
}
