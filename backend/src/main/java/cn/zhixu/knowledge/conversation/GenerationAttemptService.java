package cn.zhixu.knowledge.conversation;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class GenerationAttemptService {
  public record Handle(long id, long conversationId, long ownerId, String requestKey) {}

  public record View(
      long id,
      String requestKey,
      String state,
      Instant startedAt,
      Instant deadlineAt,
      Instant cancelRequestedAt,
      Instant finishedAt,
      Long turnId,
      String reason) {}

  private static final String ACTIVE = "('PREPARING','GENERATING','CANCEL_REQUESTED')";
  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final AuditService audit;
  private final Clock clock;
  private final ObjectMapper mapper;

  public GenerationAttemptService(
      JdbcTemplate jdbc,
      AccountService accounts,
      AuditService audit,
      Clock clock,
      ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.audit = audit;
    this.clock = clock;
    this.mapper = mapper;
  }

  private Instant now() {
    return clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
  }

  private long owned(String actor, long conversation, boolean lock) {
    var user = accounts.require(actor);
    if (user.mustChangePassword()) throw ApiException.forbidden();
    // Admission takes the same user-before-conversation order as conversation deletion.
    // It never acquires a library lock and commits before retrieval begins.
    if (lock) {
      jdbc.queryForObject("SELECT id FROM app_user WHERE id=? FOR UPDATE", Long.class, user.id());
      accounts.require(actor);
    }
    var found =
        jdbc.query(
            "SELECT id FROM knowledge_conversation WHERE id=? AND owner_id=?"
                + (lock ? " FOR UPDATE" : ""),
            (r, n) -> r.getLong(1),
            conversation,
            user.id());
    if (found.isEmpty()) throw ApiException.hidden();
    return user.id();
  }

  public static String key(String input) {
    if (input == null || !input.matches("[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}"))
      throw new ApiException(400, "生成请求编号无效");
    return input.toLowerCase(Locale.ROOT);
  }

  public static final class InProgress extends ApiException {
    public InProgress() {
      super(429, "该生成仍在处理，请稍后用原请求标识重试");
    }
  }

  /** A quota rejection before model admission must leave the API request key retryable. */
  public boolean releaseBeforeModelCall(Handle handle) {
    return jdbc.update(
            "DELETE FROM conversation_generation WHERE id=? AND state='GENERATING' AND NOT EXISTS"
                + " (SELECT 1 FROM model_call WHERE conversation_id=? AND request_key=?)",
            handle.id(),
            handle.conversationId(),
            handle.requestKey())
        == 1;
  }

  private View row(java.sql.ResultSet r, int n) throws java.sql.SQLException {
    var cancel = r.getTimestamp("cancel_requested_at");
    var finish = r.getTimestamp("finished_at");
    return new View(
        r.getLong("id"),
        r.getString("request_key"),
        r.getString("state"),
        r.getTimestamp("started_at").toInstant(),
        r.getTimestamp("deadline_at").toInstant(),
        cancel == null ? null : cancel.toInstant(),
        finish == null ? null : finish.toInstant(),
        r.getObject("turn_id", Long.class),
        r.getString("reason"));
  }

  private void expire(String actor, long conversation) {
    var at = Timestamp.from(now());
    var expired =
        jdbc.query(
            "SELECT id FROM conversation_generation WHERE conversation_id=? AND state IN "
                + ACTIVE
                + " AND deadline_at<=? FOR UPDATE",
            (r, n) -> r.getLong(1),
            conversation,
            at);
    jdbc.update(
        "UPDATE conversation_generation SET state='TIMED_OUT',reason='DEADLINE',finished_at=? WHERE"
            + " conversation_id=? AND state IN "
            + ACTIVE
            + " AND deadline_at<=?",
        at,
        conversation,
        at);
    for (long id : expired) audit.record(actor, "GENERATION_TIMED_OUT", "GENERATION", id);
  }

  public Handle begin(
      String actor, long conversation, long version, String nonce, String question, Long retry) {
    String request = key(nonce);
    if (version < 0 || (retry != null && retry < 1)) throw new ApiException(400, "生成参数无效");
    String normalized = question == null ? "" : question.strip();
    if (retry == null
        && (normalized.isEmpty()
            || normalized.codePointCount(0, normalized.length()) > 256
            || normalized.codePoints().anyMatch(Character::isISOControl)))
      throw new ApiException(400, "请输入1至256个字符，不含控制字符");
    long owner = owned(actor, conversation, true);
    String hash;
    try {
      hash =
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(
                          mapper.writeValueAsBytes(
                              List.of(
                                  retry == null ? normalized : "", retry == null ? 0L : retry))));
    } catch (Exception impossible) {
      throw new IllegalStateException("Cannot fingerprint generation", impossible);
    }
    var old =
        jdbc.query(
            "SELECT id,payload_hash,state FROM conversation_generation WHERE conversation_id=? AND"
                + " request_key=?",
            (r, n) -> new Object[] {r.getLong(1), r.getString(2), r.getString(3)},
            conversation,
            request);
    if (!old.isEmpty() && !old.getFirst()[1].equals(hash)) throw ApiException.conflict();
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM conversation_turn WHERE conversation_id=? AND request_key=?",
            Long.class,
            conversation,
            request)
        > 0) return new Handle(0, conversation, owner, request);
    expire(actor, conversation);
    if (!old.isEmpty()) {
      var current =
          jdbc.queryForObject(
              "SELECT state FROM conversation_generation WHERE id=?",
              String.class,
              old.getFirst()[0]);
      if (List.of("PREPARING", "GENERATING", "CANCEL_REQUESTED").contains(current))
        throw new InProgress();
      throw new ApiException(409, "该尝试已结束，请以新的尝试编号重新生成");
    }
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM conversation_generation WHERE conversation_id=? AND state IN "
                + ACTIVE,
            Long.class,
            conversation)
        > 0) throw new ApiException(429, "本会话已有生成在处理，请先等待或停止该次生成");
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM conversation_generation WHERE conversation_id=?",
            Long.class,
            conversation)
        >= 200) throw new ApiException(409, "本会话已有200次生成尝试，请新建会话");
    Instant at = now();
    jdbc.update(
        "INSERT INTO"
            + " conversation_generation(conversation_id,owner_id,request_key,payload_hash,state,started_at,deadline_at)"
            + " VALUES (?,?,?,?,'PREPARING',?,?)",
        conversation,
        owner,
        request,
        hash,
        Timestamp.from(at),
        Timestamp.from(at.plusSeconds(60)));
    long id =
        jdbc.queryForObject(
            "SELECT id FROM conversation_generation WHERE conversation_id=? AND request_key=?",
            Long.class,
            conversation,
            request);
    audit.record(actor, "GENERATION_STARTED", "GENERATION", id);
    return new Handle(id, conversation, owner, request);
  }

  private View current(Handle handle, boolean lock) {
    var rows =
        jdbc.query(
            "SELECT * FROM conversation_generation WHERE id=? AND owner_id=? AND conversation_id=?"
                + (lock ? " FOR UPDATE" : ""),
            this::row,
            handle.id(),
            handle.ownerId(),
            handle.conversationId());
    if (rows.isEmpty()) throw ApiException.hidden();
    return rows.getFirst();
  }

  private void requireActive(View view) {
    if (view.state().equals("CANCEL_REQUESTED") || view.state().equals("CANCELLED"))
      throw new GenerationControl.Stopped(409, "生成已停止");
    if (!now().isBefore(view.deadlineAt()) || view.state().equals("TIMED_OUT"))
      throw new GenerationControl.Stopped(504, "生成已超时，请重新生成");
    if (!List.of("PREPARING", "GENERATING").contains(view.state()))
      throw new GenerationControl.Stopped(409, "本次生成已结束");
  }

  public void check(Handle handle) {
    if (handle.id() != 0) requireActive(current(handle, false));
  }

  public void running(Handle handle) {
    if (handle.id() == 0) return;
    requireActive(current(handle, true));
    jdbc.update("UPDATE conversation_generation SET state='GENERATING' WHERE id=?", handle.id());
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void lockForCommit(Handle handle) {
    if (handle.id() != 0) requireActive(current(handle, true));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void succeeded(String actor, Handle handle) {
    if (handle.id() == 0) return;
    requireActive(current(handle, true));
    long turn =
        jdbc.queryForObject(
            "SELECT id FROM conversation_turn WHERE conversation_id=? AND request_key=?",
            Long.class,
            handle.conversationId(),
            handle.requestKey());
    jdbc.update(
        "UPDATE conversation_generation SET state='SUCCEEDED',turn_id=?,finished_at=? WHERE id=?",
        turn,
        Timestamp.from(now()),
        handle.id());
    audit.record(actor, "GENERATION_SUCCEEDED", "GENERATION", handle.id());
  }

  public void failed(String actor, Handle handle, RuntimeException failure) {
    if (handle == null || handle.id() == 0) return;
    var rows =
        jdbc.query(
            "SELECT * FROM conversation_generation WHERE id=? AND owner_id=? FOR UPDATE",
            this::row,
            handle.id(),
            handle.ownerId());
    if (rows.isEmpty()) return;
    var current = rows.getFirst();
    if (!List.of("PREPARING", "GENERATING", "CANCEL_REQUESTED").contains(current.state())) return;
    int code = failure instanceof ApiException api ? api.status : 500;
    String state =
        current.state().equals("CANCEL_REQUESTED")
            ? "CANCELLED"
            : failure instanceof GenerationControl.Disconnected
                ? "FAILED"
                : code == 504
                    ? "TIMED_OUT"
                    : List.of(401, 403, 404, 409).contains(code) ? "REJECTED" : "FAILED";
    String reason =
        state.equals("CANCELLED")
            ? "USER_STOP"
            : failure instanceof GenerationControl.Disconnected
                ? "CONNECTION_CLOSED"
                : state.equals("TIMED_OUT")
                    ? "DEADLINE"
                    : state.equals("REJECTED") ? "AUTH_OR_STATE_CHANGED" : "REQUEST_FAILED";
    jdbc.update(
        "UPDATE conversation_generation SET state=?,reason=?,finished_at=? WHERE id=?",
        state,
        reason,
        Timestamp.from(now()),
        handle.id());
    audit.record(actor, "GENERATION_" + state, "GENERATION", handle.id());
  }

  public List<View> history(String actor, long conversation) {
    long owner = owned(actor, conversation, false);
    expire(actor, conversation);
    return jdbc.query(
        "SELECT * FROM conversation_generation WHERE conversation_id=? AND owner_id=? ORDER BY id"
            + " DESC LIMIT 200",
        this::row,
        conversation,
        owner);
  }

  public View cancel(String actor, long conversation, String nonce) {
    long owner = owned(actor, conversation, false);
    String request = key(nonce);
    var rows =
        jdbc.query(
            "SELECT * FROM conversation_generation WHERE conversation_id=? AND owner_id=? AND"
                + " request_key=? FOR UPDATE",
            this::row,
            conversation,
            owner,
            request);
    if (rows.isEmpty()) throw new ApiException(404, "本次生成尚未登记或已移除，请刷新记录");
    var current = rows.getFirst();
    if (List.of("PREPARING", "GENERATING", "CANCEL_REQUESTED").contains(current.state())
        && !now().isBefore(current.deadlineAt())) {
      jdbc.update(
          "UPDATE conversation_generation SET state='TIMED_OUT',reason='DEADLINE',finished_at=?"
              + " WHERE id=?",
          Timestamp.from(now()),
          current.id());
      audit.record(actor, "GENERATION_TIMED_OUT", "GENERATION", current.id());
      return jdbc.queryForObject(
          "SELECT * FROM conversation_generation WHERE id=?", this::row, current.id());
    }
    if (List.of("PREPARING", "GENERATING").contains(current.state())) {
      jdbc.update(
          "UPDATE conversation_generation SET state='CANCEL_REQUESTED',cancel_requested_at=? WHERE"
              + " id=?",
          Timestamp.from(now()),
          current.id());
      audit.record(actor, "GENERATION_CANCEL_REQUESTED", "GENERATION", current.id());
    }
    return jdbc.queryForObject(
        "SELECT * FROM conversation_generation WHERE id=?", this::row, current.id());
  }
}
