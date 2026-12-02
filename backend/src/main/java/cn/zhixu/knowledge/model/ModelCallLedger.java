package cn.zhixu.knowledge.model;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.conversation.AnswerModel;
import java.math.BigDecimal;
import java.time.*;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Invocation evidence and reservations survive rollback of the calling business transaction. */
@Service
public class ModelCallLedger {
  public static final ZoneId BUDGET_ZONE = ZoneId.of("Asia/Shanghai");

  public record Quota(
      long userId,
      long version,
      Long monthlyTokens,
      Integer maxConcurrent,
      String month,
      String timeZone,
      String accountedTokens,
      long unknownCalls,
      long inFlight) {}

  private final ModelLedgerDatabase database;
  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final Clock clock;

  public ModelCallLedger(ModelLedgerDatabase database, AuditService audit, Clock clock) {
    this.database = database;
    this.jdbc = database.jdbc();
    this.audit = audit;
    this.clock = clock;
  }

  private String month() {
    return YearMonth.from(clock.instant().atZone(BUDGET_ZONE)).toString();
  }

  private void lockAccount(long userId) {
    jdbc.update(
        "INSERT INTO model_account_quota(user_id) VALUES (?) ON DUPLICATE KEY UPDATE"
            + " user_id=user_id",
        userId);
    jdbc.queryForObject(
        "SELECT user_id FROM model_account_quota WHERE user_id=? FOR UPDATE", Long.class, userId);
  }

  private Quota quota(long userId) {
    String month = month();
    var policies =
        jdbc.query(
            "SELECT * FROM model_account_quota WHERE user_id=?",
            (r, n) ->
                new Object[] {
                  r.getLong("version"),
                  r.getObject("monthly_tokens", Long.class),
                  r.getObject("max_concurrent", Integer.class)
                },
            userId);
    var policy = policies.isEmpty() ? new Object[] {0L, null, null} : policies.getFirst();
    var totals =
        jdbc.queryForMap(
            "SELECT COALESCE(SUM(CASE WHEN input_tokens IS NOT NULL THEN CAST(input_tokens AS"
                + " DECIMAL(30,0))+output_tokens ELSE reserved_tokens END),0) AS"
                + " accounted,COALESCE(SUM(CASE WHEN input_tokens IS NULL AND reserved_tokens IS"
                + " NULL THEN 1 ELSE 0 END),0) AS unknown_calls FROM model_call WHERE user_id=? AND"
                + " budget_month=? AND simulated=FALSE",
            userId,
            month);
    long inFlight =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE user_id=? AND state='PENDING'",
            Long.class,
            userId);
    return new Quota(
        userId,
        (Long) policy[0],
        (Long) policy[1],
        (Integer) policy[2],
        month,
        BUDGET_ZONE.getId(),
        totals.get("accounted").toString(),
        ((Number) totals.get("unknown_calls")).longValue(),
        inFlight);
  }

  public Quota getQuota(long userId) {
    return database.transaction(() -> quota(userId));
  }

  public Quota saveQuota(
      String actor, long userId, long version, Long monthlyTokens, Integer maxConcurrent) {
    return database.transaction(
        () -> {
          lockAccount(userId);
          if (jdbc.queryForObject(
                  "SELECT COUNT(*) FROM app_user WHERE username=? AND enabled=TRUE AND"
                      + " must_change_password=FALSE AND system_role='ADMIN'",
                  Long.class,
                  actor)
              != 1) throw ApiException.forbidden();
          var current = quota(userId);
          if (current.version() != version) throw ApiException.conflict();
          jdbc.update(
              "UPDATE model_account_quota SET version=version+1,monthly_tokens=?,max_concurrent=?,"
                  + "updated_at=CURRENT_TIMESTAMP(6) WHERE user_id=?",
              monthlyTokens,
              maxConcurrent,
              userId);
          audit.recordOn(jdbc, actor, "MODEL_QUOTA_UPDATED", "USER", userId);
          return quota(userId);
        });
  }

  public String begin(
      String actor,
      long userId,
      long libraryId,
      long conversationId,
      String requestKey,
      String engine,
      boolean simulated,
      Long promptRevision,
      Long configurationRevision,
      Long reservationTokens) {
    return begin(actor, userId, libraryId, conversationId, requestKey, engine, simulated,
        promptRevision, configurationRevision, reservationTokens, "GENERATION");
  }

  String begin(
      String actor, long userId, long libraryId, long conversationId, String requestKey,
      String engine, boolean simulated, Long promptRevision, Long configurationRevision,
      Long reservationTokens, String stage) {
    return database.transaction(
        () -> {
          lockAccount(userId);
          if (jdbc.queryForObject(
                  "SELECT COUNT(*) FROM model_call WHERE conversation_id=? AND request_key=?",
                  Long.class,
                  conversationId,
                  requestKey)
              > 0) throw new ApiException(409, "该请求已有模型调用记录，请先核对会话和调用状态，再以新请求重试");
          var quota = quota(userId);
          if (quota.maxConcurrent() != null && quota.inFlight() >= quota.maxConcurrent())
            throw new ApiException(429, "当前账号的模型并发已达上限，请稍后重试");
          Long reserved = simulated ? null : reservationTokens;
          if (reserved != null && reserved <= 0) throw new ApiException(409, "模型用量预占上限无效");
          if (!simulated && quota.monthlyTokens() != null) {
            if (reserved == null) throw new ApiException(409, "模型适配器尚未提供可信的Token上限，无法在配额内调用");
            if (quota.unknownCalls() > 0
                || new BigDecimal(quota.accountedTokens())
                        .add(BigDecimal.valueOf(reserved))
                        .compareTo(BigDecimal.valueOf(quota.monthlyTokens()))
                    > 0) throw new ApiException(429, "当前账号本月Token额度不足或存在待核对用量");
          }
          String id = UUID.randomUUID().toString();
          try {
            jdbc.update(
                "INSERT INTO model_call(request_id,conversation_id,request_key,user_id,library_id,"
                    + "task_type,engine_id,simulated,state,prompt_revision,configuration_revision,budget_month,reserved_tokens,call_stage)"
                    + " VALUES (?,?,?,?,?,'ANSWER',?,?,'PENDING',?,?,?,?,?)",
                id,
                conversationId,
                requestKey,
                userId,
                libraryId,
                engine,
                simulated,
                promptRevision,
                configurationRevision,
                quota.month(),
                reserved,
                stage);
          } catch (DuplicateKeyException duplicate) {
            throw ApiException.conflict();
          }
          audit.recordOn(jdbc, actor, "MODEL_CALL_STARTED", "MODEL_CALL", id);
          return id;
        });
  }

  public void finish(String actor, String requestId, String state, AnswerModel.Usage usage) {
    database.transaction(
        () -> {
          if (!state.equals("SUCCEEDED") && !state.equals("FAILED"))
            throw new IllegalArgumentException("Invalid invocation outcome");
          long userId =
              jdbc.queryForObject(
                  "SELECT user_id FROM model_call WHERE request_id=?", Long.class, requestId);
          lockAccount(userId);
          var current =
              jdbc.queryForMap("SELECT * FROM model_call WHERE request_id=? FOR UPDATE", requestId);
          boolean reconciled = !current.get("state").equals("PENDING");
          if (reconciled) {
            if (!current.get("state").equals(state)) throw ApiException.conflict();
            if (usage == null) return null;
            if (current.get("input_tokens") != null) {
              if (((Number) current.get("input_tokens")).longValue() != usage.inputTokens()
                  || ((Number) current.get("output_tokens")).longValue() != usage.outputTokens()
                  || !current.get("provider_request_id").equals(usage.providerRequestId()))
                throw ApiException.conflict();
              return null;
            }
          }
          if (usage != null && Boolean.TRUE.equals(current.get("simulated")))
            throw new IllegalArgumentException("Simulated calls cannot report provider tokens");
          try {
            jdbc.update(
                "UPDATE model_call SET"
                    + " state=?,input_tokens=?,output_tokens=?,provider_request_id=?,provider_receipt_hash=?,finished_at=COALESCE(finished_at,CURRENT_TIMESTAMP(6))"
                    + " WHERE request_id=?",
                state,
                usage == null ? null : usage.inputTokens(),
                usage == null ? null : usage.outputTokens(),
                usage == null ? null : usage.providerRequestId(),
                usage == null
                    ? null
                    : receiptHash(current.get("engine_id").toString(), usage.providerRequestId()),
                requestId);
          } catch (DuplicateKeyException duplicate) {
            throw new ApiException(409, "提供方用量回执已关联其他调用，需核对后处理");
          }
          audit.recordOn(
              jdbc,
              actor,
              reconciled ? "MODEL_CALL_USAGE_RECONCILED" : "MODEL_CALL_" + state,
              "MODEL_CALL",
              requestId);
          // Unknown usage keeps the full reservation. Only an actual receipt releases the unused
          // part.
          return null;
        });
  }

  private String receiptHash(String engine, String providerId) {
    try {
      return java.util.HexFormat.of()
          .formatHex(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(
                      (engine + "\u0000" + providerId)
                          .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException(unavailable);
    }
  }
}
