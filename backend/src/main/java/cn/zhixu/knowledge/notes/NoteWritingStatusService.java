package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.model.ModelCallLedger;
import java.time.Clock;
import java.time.YearMonth;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Reports deployment settings and aggregate usage without contacting the configured provider. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED, readOnly = true)
public class NoteWritingStatusService {
  public record Usage(
      String month,
      long started,
      long succeeded,
      long failed,
      long inProgress,
      long expired,
      long reported,
      long simulated,
      String inputTokens,
      String outputTokens) {}

  public record Status(
      boolean enabled,
      String model,
      int approvedAccountCount,
      int approvedLibraryCount,
      int monthlyCallLimit,
      int timeoutSeconds,
      Usage usage) {}

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final NoteWritingProvider provider;
  private final NoteWritingModelService policy;
  private final NoteWritingReferences references;
  private final Clock clock;

  NoteWritingStatusService(
      JdbcTemplate jdbc,
      AccountService accounts,
      NoteWritingProvider provider,
      NoteWritingModelService policy,
      NoteWritingReferences references,
      Clock clock) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.provider = provider;
    this.policy = policy;
    this.references = references;
    this.clock = clock;
  }

  public Status status(String actor) {
    requireAdmin(actor);
    String month = YearMonth.from(clock.instant().atZone(ModelCallLedger.BUDGET_ZONE)).toString();
    var usage =
        jdbc.queryForObject(
            """
            SELECT COUNT(*) AS started_count,
                   COUNT(CASE WHEN state='SUCCEEDED' THEN 1 END) AS success_count,
                   COUNT(CASE WHEN state='FAILED' THEN 1 END) AS failure_count,
                   COUNT(CASE WHEN state='PENDING' AND lease_until>CURRENT_TIMESTAMP(6) THEN 1 END) AS active_count,
                   COUNT(CASE WHEN state='PENDING' AND lease_until<=CURRENT_TIMESTAMP(6) THEN 1 END) AS expired_count,
                   COUNT(CASE WHEN input_tokens IS NOT NULL AND output_tokens IS NOT NULL THEN 1 END) AS reported_count,
                   COUNT(CASE WHEN simulated=TRUE THEN 1 END) AS simulated_count,
                   SUM(input_tokens) AS input_total,
                   SUM(output_tokens) AS output_total
            FROM note_writing_call WHERE budget_month=?
            """,
            (row, index) ->
                new Usage(
                    month,
                    row.getLong("started_count"),
                    row.getLong("success_count"),
                    row.getLong("failure_count"),
                    row.getLong("active_count"),
                    row.getLong("expired_count"),
                    row.getLong("reported_count"),
                    row.getLong("simulated_count"),
                    row.getString("input_total"),
                    row.getString("output_total")),
            month);
    requireAdmin(actor);
    return new Status(
        provider.enabled(),
        provider.enabled() ? provider.model() : null,
        policy.configuredAccountCount(),
        references.configuredLibraryCount(),
        policy.monthlyLimit(),
        provider.timeoutSeconds(),
        usage);
  }

  private void requireAdmin(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword() || !"ADMIN".equals(account.systemRole()))
      throw ApiException.forbidden();
  }
}
