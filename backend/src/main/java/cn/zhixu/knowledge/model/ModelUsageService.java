package cn.zhixu.knowledge.model;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED, readOnly = true)
public class ModelUsageService {
  public record Filter(
      Instant from,
      Instant until,
      Long userId,
      Long libraryId,
      String task,
      String state,
      String mode) {}

  public record Entry(
      long id,
      String requestId,
      long userId,
      long libraryId,
      String task,
      String stage,
      String engine,
      boolean simulated,
      String state,
      String inputTokens,
      String outputTokens,
      String providerRequestId,
      Long promptRevision,
      Long configurationRevision,
      Instant createdAt,
      Instant finishedAt) {}

  public record Summary(
      long calls,
      long simulatedCalls,
      long providerCalls,
      long succeeded,
      long failed,
      long pending,
      long reportedCalls,
      long unreportedProviderCalls,
      String inputTokens,
      String outputTokens) {}

  public record Page(Summary summary, List<Entry> items, Long nextBefore) {}

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final ModelCallLedger ledger;

  public ModelUsageService(JdbcTemplate jdbc, AccountService accounts, ModelCallLedger ledger) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.ledger = ledger;
  }

  private void account(String actor, long userId) {
    admin(actor);
    if (userId <= 0
        || jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE id=?", Long.class, userId) != 1)
      throw ApiException.hidden();
  }

  public ModelCallLedger.Quota getQuota(String actor, long userId) {
    account(actor, userId);
    var result = ledger.getQuota(userId);
    admin(actor);
    return result;
  }

  public ModelCallLedger.Quota saveQuota(
      String actor, long userId, long version, Long monthlyTokens, Integer maxConcurrent) {
    account(actor, userId);
    if (version < 0
        || monthlyTokens != null && (monthlyTokens < 1 || monthlyTokens > 1000000000000L)
        || maxConcurrent != null && (maxConcurrent < 1 || maxConcurrent > 20))
      throw new ApiException(400, "请检查月度Token额度和并发上限");
    return ledger.saveQuota(actor, userId, version, monthlyTokens, maxConcurrent);
  }

  private void admin(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword() || !account.systemRole().equals("ADMIN"))
      throw ApiException.forbidden();
  }

  public Page list(String actor, Filter f, Long before, int size) {
    admin(actor);
    if (f.from() == null
        || f.until() == null
        || !f.from().isBefore(f.until())
        || Duration.between(f.from(), f.until()).compareTo(Duration.ofDays(366)) > 0
        || f.userId() != null && f.userId() <= 0
        || f.libraryId() != null && f.libraryId() <= 0
        || f.task() != null && !f.task().equals("ANSWER")
        || f.state() != null && !List.of("PENDING", "SUCCEEDED", "FAILED").contains(f.state())
        || f.mode() != null && !List.of("SIMULATED", "PROVIDER").contains(f.mode())
        || before != null && before <= 0
        || size < 1
        || size > 50) throw new ApiException(400, "请检查时间范围（最多366天）、账号、知识库、任务和分页条件");
    StringBuilder where = new StringBuilder(" WHERE created_at>=? AND created_at<?");
    List<Object> args =
        new ArrayList<>(List.of(Timestamp.from(f.from()), Timestamp.from(f.until())));
    if (f.userId() != null) {
      where.append(" AND user_id=?");
      args.add(f.userId());
    }
    if (f.libraryId() != null) {
      where.append(" AND library_id=?");
      args.add(f.libraryId());
    }
    if (f.task() != null) {
      where.append(" AND task_type=?");
      args.add(f.task());
    }
    if (f.state() != null) {
      where.append(" AND state=?");
      args.add(f.state());
    }
    if (f.mode() != null) {
      where.append(" AND simulated=?");
      args.add(f.mode().equals("SIMULATED"));
    }
    var summary =
        jdbc.queryForObject(
            "SELECT COUNT(*) AS calls,COALESCE(SUM(CASE WHEN simulated=TRUE THEN 1 ELSE 0 END),0)"
                + " AS simulated_calls,COALESCE(SUM(CASE WHEN simulated=FALSE THEN 1 ELSE 0 END),0)"
                + " AS provider_calls,COALESCE(SUM(CASE WHEN state='SUCCEEDED' THEN 1 ELSE 0"
                + " END),0) AS succeeded,COALESCE(SUM(CASE WHEN state='FAILED' THEN 1 ELSE 0"
                + " END),0) AS failed,COALESCE(SUM(CASE WHEN state='PENDING' THEN 1 ELSE 0 END),0)"
                + " AS pending,COALESCE(SUM(CASE WHEN input_tokens IS NOT NULL THEN 1 ELSE 0"
                + " END),0) AS reported,COALESCE(SUM(CASE WHEN simulated=FALSE AND input_tokens IS"
                + " NULL THEN 1 ELSE 0 END),0) AS unreported,SUM(input_tokens) AS"
                + " input_total,SUM(output_tokens) AS output_total FROM model_call"
                + where,
            (r, n) ->
                new Summary(
                    r.getLong("calls"),
                    r.getLong("simulated_calls"),
                    r.getLong("provider_calls"),
                    r.getLong("succeeded"),
                    r.getLong("failed"),
                    r.getLong("pending"),
                    r.getLong("reported"),
                    r.getLong("unreported"),
                    r.getString("input_total"),
                    r.getString("output_total")),
            args.toArray());
    if (before != null) {
      where.append(" AND id<?");
      args.add(before);
    }
    args.add(size + 1);
    var rows =
        jdbc.query(
            "SELECT * FROM model_call" + where + " ORDER BY id DESC LIMIT ?",
            (r, n) ->
                new Entry(
                    r.getLong("id"),
                    r.getString("request_id"),
                    r.getLong("user_id"),
                    r.getLong("library_id"),
                    r.getString("task_type"),
                    r.getString("call_stage"),
                    r.getString("engine_id"),
                    r.getBoolean("simulated"),
                    r.getString("state"),
                    r.getString("input_tokens"),
                    r.getString("output_tokens"),
                    r.getString("provider_request_id"),
                    r.getObject("prompt_revision", Long.class),
                    r.getObject("configuration_revision", Long.class),
                    r.getTimestamp("created_at").toInstant(),
                    r.getTimestamp("finished_at") == null
                        ? null
                        : r.getTimestamp("finished_at").toInstant()),
            args.toArray());
    boolean more = rows.size() > size;
    var items = List.copyOf(rows.subList(0, Math.min(rows.size(), size)));
    admin(actor);
    return new Page(summary, items, more ? items.getLast().id() : null);
  }
}
