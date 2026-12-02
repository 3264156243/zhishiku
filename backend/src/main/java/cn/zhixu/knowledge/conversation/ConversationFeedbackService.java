package cn.zhixu.knowledge.conversation;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class ConversationFeedbackService {
  public record Feedback(
      long turnId,
      long version,
      String state,
      String rating,
      String issue,
      String comment,
      Instant updatedAt) {}

  public record Detail(
      long conversationVersion, Feedback current, List<Feedback> history, Long nextBefore) {}

  private final JdbcTemplate jdbc;
  private final ConversationService conversations;
  private final AccountService accounts;
  private final AuditService audit;

  public ConversationFeedbackService(
      JdbcTemplate jdbc,
      ConversationService conversations,
      AccountService accounts,
      AuditService audit) {
    this.jdbc = jdbc;
    this.conversations = conversations;
    this.accounts = accounts;
    this.audit = audit;
  }

  private Feedback row(java.sql.ResultSet r, int n) throws java.sql.SQLException {
    return new Feedback(
        r.getLong("turn_id"),
        r.getLong("version"),
        r.getString("state"),
        r.getString("rating"),
        r.getString("issue"),
        r.getString("comment"),
        r.getTimestamp("updated_at").toInstant());
  }

  private Feedback current(long turn) {
    var rows = jdbc.query("SELECT * FROM conversation_feedback WHERE turn_id=?", this::row, turn);
    return rows.isEmpty() ? new Feedback(turn, 0, "EMPTY", null, null, "", null) : rows.getFirst();
  }

  private void recheck(String actor) {
    if (accounts.require(actor).mustChangePassword()) throw ApiException.forbidden();
  }

  public Detail get(String actor, long conversation, long turn, Long before) {
    if (before != null && before <= 0) throw new ApiException(400, "历史页码无效");
    var scope = conversations.feedbackScope(actor, conversation, turn, null, false);
    var history =
        jdbc.query(
            "SELECT turn_id,version,state,rating,issue,comment,created_at AS updated_at FROM"
                + " conversation_feedback_revision WHERE turn_id=? AND version<? ORDER BY version"
                + " DESC LIMIT 21",
            this::row,
            turn,
            before == null ? Long.MAX_VALUE : before);
    Long next = history.size() > 20 ? history.get(19).version() : null;
    recheck(actor);
    return new Detail(
        scope.conversationVersion(), current(turn), history.stream().limit(20).toList(), next);
  }

  public Feedback save(
      String actor,
      long conversation,
      long turn,
      long conversationVersion,
      long version,
      String rating,
      String issue,
      String input) {
    conversations.feedbackScope(actor, conversation, turn, conversationVersion, true);
    if (version < 0 || !List.of("HELPFUL", "NOT_HELPFUL").contains(rating == null ? "" : rating))
      throw new ApiException(400, "请选择有帮助或需改进");
    if (!List.of(
                "NONE", "INCORRECT", "OUTDATED", "INCOMPLETE", "IRRELEVANT", "NO_EVIDENCE", "OTHER")
            .contains(issue == null ? "" : issue)
        || (rating.equals("HELPFUL") != issue.equals("NONE")))
      throw new ApiException(400, "请选择与评价一致的问题类型");
    String comment = input == null ? "" : input.strip();
    if (comment.codePointCount(0, comment.length()) > 2000
        || comment.codePoints().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\t')
        || (rating.equals("NOT_HELPFUL") && comment.isBlank()))
      throw new ApiException(400, "需改进时请填写说明，最多2000字，不含不可见控制字符");
    var old = current(turn);
    if (old.state().equals("ACTIVE")
        && Objects.equals(old.rating(), rating)
        && Objects.equals(old.issue(), issue)
        && old.comment().equals(comment)
        && (old.version() == version || old.version() == version + 1)) {
      recheck(actor);
      return old;
    }
    if (old.version() != version) throw ApiException.conflict();
    return write(actor, turn, old, "ACTIVE", rating, issue, comment, "CONVERSATION_FEEDBACK_SAVED");
  }

  public Feedback withdraw(
      String actor, long conversation, long turn, long conversationVersion, long version) {
    conversations.feedbackScope(actor, conversation, turn, conversationVersion, true);
    if (version < 0) throw ApiException.conflict();
    var old = current(turn);
    if (old.state().equals("WITHDRAWN")
        && (old.version() == version || old.version() == version + 1)) {
      recheck(actor);
      return old;
    }
    if (old.version() != version || old.state().equals("EMPTY")) throw ApiException.conflict();
    return write(actor, turn, old, "WITHDRAWN", null, null, "", "CONVERSATION_FEEDBACK_WITHDRAWN");
  }

  private Feedback write(
      String actor,
      long turn,
      Feedback old,
      String state,
      String rating,
      String issue,
      String comment,
      String action) {
    long next = Math.addExact(old.version(), 1);
    if (old.version() == 0)
      jdbc.update(
          "INSERT INTO conversation_feedback(turn_id,version,state,rating,issue,comment) VALUES"
              + " (?,?,?,?,?,?)",
          turn,
          next,
          state,
          rating,
          issue,
          comment);
    else
      jdbc.update(
          "UPDATE conversation_feedback SET"
              + " version=?,state=?,rating=?,issue=?,comment=?,updated_at=CURRENT_TIMESTAMP(6)"
              + " WHERE turn_id=?",
          next,
          state,
          rating,
          issue,
          comment,
          turn);
    jdbc.update(
        "INSERT INTO conversation_feedback_revision(turn_id,version,state,rating,issue,comment)"
            + " VALUES (?,?,?,?,?,?)",
        turn,
        next,
        state,
        rating,
        issue,
        comment);
    // Only identifiers and action enter the shared audit stream, never private feedback text.
    audit.record(actor, action, "CONVERSATION_TURN", turn);
    recheck(actor);
    return current(turn);
  }
}
