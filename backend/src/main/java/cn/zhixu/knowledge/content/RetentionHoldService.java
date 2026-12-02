package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class RetentionHoldService {
  public record State(
      boolean active, long version, String reason, String changedBy, Instant changedAt) {}

  public record Event(
      long id,
      String action,
      String actor,
      String actorName,
      String reason,
      long holdVersion,
      Instant createdAt) {}

  public record History(List<Event> items, Long nextBefore) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final Clock clock;
  private final TransactionTemplate independent;

  public RetentionHoldService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      AuditService audit,
      Clock clock,
      PlatformTransactionManager manager) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
    this.clock = clock;
    independent = new TransactionTemplate(manager);
    independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    independent.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  private AccountService.Account authorize(String actor, long document) {
    if (document < 1) throw new ApiException(400, "资料编号无效");
    var initial = content.metadata(document);
    content.lock(initial.libraryId());
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw new ApiException(401, "请重新登录");
    content.requireGovernanceRead(document, account.id());
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_purge WHERE document_id=?", Integer.class, document)
        > 0) throw new ApiException(410, "资料已永久删除，不能修改保留状态");
    return account;
  }

  State load(long document, boolean lock) {
    return jdbc
        .query(
            "SELECT active,version,reason,changed_by,changed_at FROM document_retention_hold WHERE"
                + " document_id=?"
                + (lock ? " FOR UPDATE" : ""),
            (r, i) ->
                new State(
                    r.getBoolean(1),
                    r.getLong(2),
                    r.getString(3),
                    r.getString(4),
                    r.getTimestamp(5).toInstant()),
            document)
        .stream()
        .findFirst()
        .orElse(new State(false, 0, null, null, null));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public State get(String actor, long document) {
    authorize(actor, document);
    return load(document, false);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public State set(String actor, long document, long version, boolean active, String reason) {
    var account = authorize(actor, document);
    if (version < 0 || reason == null || reason.strip().isEmpty() || reason.strip().length() > 1000)
      throw new ApiException(400, "请填写1至1000字符的操作原因，并提供有效版本");
    var previous = load(document, true);
    if (previous.version() != version || previous.active() == active) throw ApiException.conflict();
    Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    String keptReason = active ? reason.strip() : previous.reason();
    if (version == 0)
      jdbc.update(
          "INSERT INTO"
              + " document_retention_hold(document_id,active,version,reason,changed_by,changed_at)"
              + " VALUES (?,?,1,?,?,?)",
          document,
          active,
          keptReason,
          account.displayName(),
          Timestamp.from(now));
    else if (jdbc.update(
            "UPDATE document_retention_hold SET"
                + " active=?,version=version+1,reason=?,changed_by=?,changed_at=? WHERE"
                + " document_id=? AND version=?",
            active,
            keptReason,
            account.displayName(),
            Timestamp.from(now),
            document,
            version)
        != 1) throw ApiException.conflict();
    append(
        actor,
        account.displayName(),
        document,
        content.metadata(document).libraryId(),
        version + 1,
        active ? "HOLD_PLACED" : "HOLD_RELEASED",
        reason.strip());
    return load(document, false);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public History history(String actor, long document, long before) {
    authorize(actor, document);
    if (before < 1) throw new ApiException(400, "历史分页参数无效");
    var rows =
        jdbc.query(
            "SELECT id,action,actor,actor_name,reason,hold_version,created_at FROM"
                + " document_retention_event WHERE document_id=? AND id<? ORDER BY id DESC LIMIT"
                + " 21",
            (r, i) ->
                new Event(
                    r.getLong(1),
                    r.getString(2),
                    r.getString(3),
                    r.getString(4),
                    r.getString(5),
                    r.getLong(6),
                    r.getTimestamp(7).toInstant()),
            document,
            before);
    var visible = rows.stream().limit(20).toList();
    return new History(visible, rows.size() > 20 ? visible.getLast().id() : null);
  }

  private void append(
      String actor,
      String name,
      long document,
      long library,
      long version,
      String action,
      String reason) {
    jdbc.update(
        "INSERT INTO"
            + " document_retention_event(document_id,library_id,hold_version,action,actor,actor_name,reason,created_at)"
            + " VALUES (?,?,?,?,?,?,?,?)",
        document,
        library,
        version,
        action,
        actor,
        name,
        reason,
        Timestamp.from(Instant.now(clock).truncatedTo(ChronoUnit.MICROS)));
    audit.record(actor, "RETENTION_" + action, "DOCUMENT", document);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void requireCleanupAllowed(String actor, long document) {
    requireUnfrozen(actor, document, "CLEANUP_BLOCKED", "资料处于保留冻结状态，不能清理历史版本。请先核对冻结原因");
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void requirePurgeAllowed(String actor, long document) {
    requireUnfrozen(actor, document, "PURGE_BLOCKED", "资料处于保留冻结状态，不能永久删除。请先核对冻结原因");
  }

  private void requireUnfrozen(String actor, long document, String action, String message) {
    var state = load(document, true);
    if (!state.active()) return;
    var account = accounts.require(actor);
    long library = content.metadata(document).libraryId();
    independent.executeWithoutResult(
        status ->
            append(
                actor,
                account.displayName(),
                document,
                library,
                state.version(),
                action,
                state.reason()));
    throw new ApiException(409, message);
  }
}
