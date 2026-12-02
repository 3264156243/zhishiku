package cn.zhixu.knowledge.notification;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.identity.AccountService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Per-library request-time inbox policy. It does not schedule or deliver notifications. */
@Service
public class ReminderPolicyService {
  public record Policy(
      long libraryId,
      String libraryName,
      String libraryState,
      boolean enabled,
      int advanceDays,
      long policyVersion,
      boolean canEdit) {}

  public record Window(long libraryId, boolean enabled, int advanceDays) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final Clock clock;

  public ReminderPolicyService(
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

  private long user(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    return account.id();
  }

  private void requireOwner(String actor, long library) {
    long user = user(actor);
    if (!content.role(library, user).equals("OWNER")
        || jdbc.queryForObject(
                "SELECT owner_id FROM knowledge_library WHERE id=?", Long.class, library)
            != user) throw ApiException.forbidden();
  }

  private static final String PROJECTION =
      "SELECT l.id,l.name,l.state,COALESCE(p.enabled,TRUE) AS"
          + " reminder_enabled,COALESCE(p.advance_days,7) AS"
          + " advance_days,COALESCE(p.policy_version,0) AS policy_version FROM knowledge_library l"
          + " LEFT JOIN library_reminder_policy p ON p.library_id=l.id ";

  private Policy row(java.sql.ResultSet row) throws java.sql.SQLException {
    String state = row.getString("state");
    return new Policy(
        row.getLong("id"),
        row.getString("name"),
        state,
        row.getBoolean("reminder_enabled"),
        row.getInt("advance_days"),
        row.getLong("policy_version"),
        state.equals("ACTIVE"));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Policy read(String actor, long library) {
    requireOwner(actor, library);
    content.lock(library);
    requireOwner(actor, library);
    var policy =
        jdbc.queryForObject(
            PROJECTION + "WHERE l.id=? AND l.state<>'DELETED'", (row, index) -> row(row), library);
    user(actor);
    return policy;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<Policy> list(String actor) {
    long user = user(actor);
    var libraries =
        jdbc.query(
            "SELECT l.id FROM knowledge_library l JOIN library_member m ON m.library_id=l.id WHERE"
                + " l.owner_id=? AND m.user_id=? AND m.member_role='OWNER' AND l.state<>'DELETED'"
                + " ORDER BY l.id",
            (row, index) -> row.getLong(1),
            user,
            user);
    for (long library : libraries) content.lock(library);
    if (libraries.isEmpty()) {
      user(actor);
      return List.of();
    }
    var args = new java.util.ArrayList<Object>();
    args.add(user);
    args.addAll(libraries);
    var policies =
        jdbc.query(
            PROJECTION
                + "JOIN library_member m ON m.library_id=l.id AND m.user_id=? WHERE"
                + " l.owner_id=m.user_id AND m.member_role='OWNER' AND l.state<>'DELETED' AND l.id"
                + " IN ("
                + String.join(",", Collections.nCopies(libraries.size(), "?"))
                + ") ORDER BY l.id",
            (row, index) -> row(row),
            args.toArray());
    user(actor);
    return policies;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void save(String actor, long library, boolean enabled, int advanceDays, long version) {
    if (advanceDays < 0 || advanceDays > 365 || version < 0)
      throw new ApiException(400, "提醒提前天数需为0至365，版本号不能小于0");
    requireOwner(actor, library);
    content.lock(library);
    requireOwner(actor, library);
    content.requireWritable(library);
    var current =
        jdbc.queryForObject(PROJECTION + "WHERE l.id=?", (row, index) -> row(row), library);
    if (current.policyVersion() != version || version == Long.MAX_VALUE)
      throw ApiException.conflict();
    long exists =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM library_reminder_policy WHERE library_id=?", Long.class, library);
    var now = Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS));
    if (exists == 0) {
      jdbc.update(
          "INSERT INTO"
              + " library_reminder_policy(library_id,enabled,advance_days,policy_version,updated_at)"
              + " VALUES (?,?,?,?,?)",
          library,
          enabled,
          advanceDays,
          1,
          now);
    } else if (jdbc.update(
            "UPDATE library_reminder_policy SET"
                + " enabled=?,advance_days=?,policy_version=policy_version+1,updated_at=? WHERE"
                + " library_id=? AND policy_version=?",
            enabled,
            advanceDays,
            now,
            library,
            version)
        != 1) throw ApiException.conflict();
    audit.record(actor, "LIBRARY_REMINDER_POLICY_SAVED", "LIBRARY", library);
    user(actor);
  }

  /** Caller holds the libraries' row locks and has already checked its business authorization. */
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Window> windows(List<Long> libraries) {
    if (libraries.isEmpty()) return List.of();
    return jdbc.query(
        "SELECT l.id,COALESCE(p.enabled,TRUE),COALESCE(p.advance_days,7) FROM knowledge_library l"
            + " LEFT JOIN library_reminder_policy p ON p.library_id=l.id WHERE l.id IN ("
            + String.join(",", Collections.nCopies(libraries.size(), "?"))
            + ") ORDER BY l.id",
        (row, index) -> new Window(row.getLong(1), row.getBoolean(2), row.getInt(3)),
        libraries.toArray());
  }
}
