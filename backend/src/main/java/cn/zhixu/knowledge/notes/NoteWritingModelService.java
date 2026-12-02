package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.identity.AccountService.Account;
import cn.zhixu.knowledge.model.ModelCallLedger;
import cn.zhixu.knowledge.model.ModelLedgerDatabase;
import java.time.Clock;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Authorizes writing separately from Q&A and reserves only metadata before calling the provider.
 */
@Service
public class NoteWritingModelService {
  private final AccountService accounts;
  private final NoteWritingProvider provider;
  private final ModelLedgerDatabase database;
  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final Clock clock;
  private final Set<String> approvedUsers;
  private final int monthlyLimit;
  private final Semaphore permits = new Semaphore(2);

  public NoteWritingModelService(
      AccountService accounts,
      NoteWritingProvider provider,
      ModelLedgerDatabase database,
      AuditService audit,
      Clock clock,
      @Value("${knowledge.writing.approved-usernames:}") String approvedUsers,
      @Value("${knowledge.writing.monthly-call-limit:30}") int monthlyLimit) {
    this.accounts = accounts;
    this.provider = provider;
    this.database = database;
    this.jdbc = database.jdbc();
    this.audit = audit;
    this.clock = clock;
    this.approvedUsers =
        Arrays.stream(approvedUsers.split(","))
            .map(String::strip)
            .filter(user -> !user.isEmpty())
            .collect(Collectors.toUnmodifiableSet());
    if (provider.enabled()
        && (this.approvedUsers.isEmpty()
            || this.approvedUsers.stream().anyMatch(user -> !user.matches("[a-zA-Z0-9_.-]{3,64}"))
            || monthlyLimit < 1
            || monthlyLimit > 1_000))
      throw new IllegalArgumentException("Invalid writing model approval configuration");
    this.monthlyLimit = monthlyLimit;
  }

  public boolean available(String actor) {
    return approved(accounts.require(actor));
  }

  public void requireAvailable(String actor) {
    approvedAccount(actor);
  }

  int configuredAccountCount() {
    return approvedUsers.size();
  }

  int monthlyLimit() {
    return monthlyLimit;
  }

  public String generate(
      String actor,
      long noteId,
      UUID requestId,
      NoteWritingSelection.Operation operation,
      String targetLanguage,
      String selection,
      List<String> references,
      Runnable revalidate) {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Writing generation must run outside the note transaction");
    var account = approvedAccount(actor);
    if (!permits.tryAcquire()) throw new ApiException(429, "写作生成请求较多，请稍后重试");
    String callId = UUID.randomUUID().toString();
    try {
      reserve(account, requestId.toString(), noteId, operation, callId);
      NoteWritingProvider.Completion completion;
      try {
        requireUnchanged(account);
        revalidate.run();
        completion = provider.complete(callId, operation, targetLanguage, selection, references);
      } catch (RuntimeException failure) {
        var usage = failure instanceof NoteWritingProvider.Failure failed ? failed.usage() : null;
        finish(account.username(), callId, "FAILED", usage);
        throw failure;
      }
      finish(account.username(), callId, "SUCCEEDED", completion.usage());
      requireUnchanged(account);
      return completion.text();
    } finally {
      permits.release();
    }
  }

  private boolean approved(Account account) {
    return provider.enabled()
        && !account.mustChangePassword()
        && approvedUsers.contains(account.username());
  }

  private Account approvedAccount(String actor) {
    var account = accounts.require(actor);
    if (!approved(account)) throw new ApiException(403, "当前账号未获批使用 AI 写作");
    return account;
  }

  private void requireUnchanged(Account previous) {
    var current = approvedAccount(previous.username());
    if (current.id() != previous.id() || current.authVersion() != previous.authVersion())
      throw new ApiException(401, "请重新登录");
  }

  private void reserve(
      Account account,
      String requestId,
      long noteId,
      NoteWritingSelection.Operation operation,
      String callId) {
    database.transaction(
        () -> {
          // All processes reserve under the same live user row lock.
          var authorized =
              jdbc.queryForList(
                  "SELECT id FROM app_user WHERE id=? AND enabled=TRUE AND "
                      + "must_change_password=FALSE AND auth_version=? FOR UPDATE",
                  Long.class,
                  account.id(),
                  account.authVersion());
          if (authorized.isEmpty()) throw new ApiException(401, "请重新登录");
          if (jdbc.queryForObject(
                  "SELECT COUNT(*) FROM note_writing_call WHERE user_id=? AND request_id=?",
                  Long.class,
                  account.id(),
                  requestId)
              != 0) throw new ApiException(409, "该写作请求已有调用记录，请核对后重新生成");
          jdbc.update(
              "UPDATE note_writing_call SET state='FAILED',finished_at=CURRENT_TIMESTAMP(6) "
                  + "WHERE user_id=? AND state='PENDING' AND lease_until<=CURRENT_TIMESTAMP(6)",
              account.id());
          if (jdbc.queryForObject(
                  "SELECT COUNT(*) FROM note_writing_call WHERE user_id=? AND state='PENDING'",
                  Long.class,
                  account.id())
              != 0) throw new ApiException(429, "当前账号已有写作生成请求");
          String month =
              YearMonth.from(clock.instant().atZone(ModelCallLedger.BUDGET_ZONE)).toString();
          if (jdbc.queryForObject(
                  "SELECT COUNT(*) FROM note_writing_call WHERE user_id=? AND budget_month=?",
                  Long.class,
                  account.id(),
                  month)
              >= monthlyLimit) throw new ApiException(429, "当前账号本月的 AI 写作次数已用完");
          jdbc.update(
              "INSERT INTO"
                  + " note_writing_call(user_id,request_id,call_id,note_id,operation,engine_id,budget_month,simulated,state,lease_until)"
                  + " VALUES"
                  + " (?,?,?,?,?,?,?,?,'PENDING',TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)))",
              account.id(),
              requestId,
              callId,
              noteId,
              operation.name(),
              provider.model(),
              month,
              provider.simulated(),
              provider.timeoutSeconds() + 10);
          audit.recordOn(
              jdbc, account.username(), "NOTE_WRITING_CALL_STARTED", "NOTE_WRITING_CALL", callId);
          return null;
        });
  }

  private void finish(String actor, String callId, String state, NoteWritingProvider.Usage usage) {
    database.transaction(
        () -> {
          int changed =
              jdbc.update(
                  "UPDATE note_writing_call SET state=?,input_tokens=?,output_tokens=?,"
                      + "finished_at=CURRENT_TIMESTAMP(6) WHERE call_id=? AND state='PENDING'",
                  state,
                  usage == null ? null : usage.inputTokens(),
                  usage == null ? null : usage.outputTokens(),
                  callId);
          if (changed != 1) throw new ApiException(409, "写作生成已超时，请重新生成");
          audit.recordOn(jdbc, actor, "NOTE_WRITING_CALL_" + state, "NOTE_WRITING_CALL", callId);
          return null;
        });
  }
}
