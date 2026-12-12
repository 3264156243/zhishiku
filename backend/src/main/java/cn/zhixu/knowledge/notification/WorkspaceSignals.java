package cn.zhixu.knowledge.notification;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.DocumentCommentService;
import cn.zhixu.knowledge.content.LibraryAccessRequestService;
import cn.zhixu.knowledge.content.ReviewQueue;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.integration.ConnectorService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** A bounded overview reuses the same authorization as each destination inbox. */
@Service
public class WorkspaceSignals {
  public record Notice(
      String key,
      String kind,
      String title,
      String detail,
      Long documentId,
      Long revision,
      Long mentionId,
      boolean read,
      Long accessRequestId,
      Long libraryId) {
    public Notice(
        String key,
        String kind,
        String title,
        String detail,
        Long documentId,
        Long revision,
        Long mentionId,
        boolean read) {
      this(key, kind, title, detail, documentId, revision, mentionId, read, null, null);
    }
  }

  public record Result(
      Instant asOf,
      int incoming,
      boolean incomingMore,
      int returned,
      boolean submissionsMore,
      long governance,
      int mentions,
      boolean mentionsMore,
      int accessRequests,
      boolean accessRequestsMore,
      List<Notice> items,
      String nextCursor) {}

  // Each inbox has its own authorization and ordering. A zero marks an exhausted feed.
  private record Cursor(
      long reviews, long submissions, long mentions, long approvals, long results, int expiryPage) {
    static Cursor parse(String raw) {
      if (raw == null)
        return new Cursor(
            Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, 0);
      if (raw.matches("(?:[0-9]{1,19}\\.){5}[0-9]{1,8}")) {
        try {
          String[] values = raw.split("\\.");
          return new Cursor(
              Long.parseLong(values[0]),
              Long.parseLong(values[1]),
              Long.parseLong(values[2]),
              Long.parseLong(values[3]),
              Long.parseLong(values[4]),
              Integer.parseInt(values[5]));
        } catch (NumberFormatException ignored) {
          // Values outside signed bigint are invalid cursors.
        }
      }
      throw new ApiException(400, "通知分页参数无效");
    }

    static String next(
        Long reviews,
        Long submissions,
        Long mentions,
        Long approvals,
        Long results,
        int expiryPage) {
      if (reviews == null
          && submissions == null
          && mentions == null
          && approvals == null
          && results == null
          && expiryPage == 0) return null;
      return String.join(
          ".",
          value(reviews),
          value(submissions),
          value(mentions),
          value(approvals),
          value(results),
          Integer.toString(expiryPage));
    }

    private static String value(Long before) {
      return before == null ? "0" : before.toString();
    }
  }

  private final AccountService accounts;
  private final ReviewQueue reviews;
  private final GovernanceTodoService governance;
  private final DocumentCommentService comments;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final LibraryAccessRequestService access;
  private final ConnectorService connector;
  private final cn.zhixu.knowledge.processing.TaskService tasks;
  private final cn.zhixu.knowledge.content.ReviewReminderService reviewReminders;

  public WorkspaceSignals(
      AccountService accounts,
      ReviewQueue reviews,
      GovernanceTodoService governance,
      DocumentCommentService comments,
      JdbcTemplate jdbc,
      Clock clock,
      LibraryAccessRequestService access,
      ConnectorService connector,
      cn.zhixu.knowledge.processing.TaskService tasks,
      cn.zhixu.knowledge.content.ReviewReminderService reviewReminders) {
    this.accounts = accounts;
    this.reviews = reviews;
    this.governance = governance;
    this.comments = comments;
    this.jdbc = jdbc;
    this.clock = clock;
    this.access = access;
    this.connector = connector;
    this.tasks = tasks;
    this.reviewReminders = reviewReminders;
  }

  private long user(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    return account.id();
  }

  public Result get(String actor) {
    return get(actor, null);
  }

  public Result get(String actor, String cursor) {
    long user = user(actor);
    Cursor page = Cursor.parse(cursor);
    var incoming =
        page.reviews() == 0
            ? new ReviewQueue.Page(List.of(), null)
            : reviews.list(actor, "incoming", page.reviews());
    var mine =
        page.submissions() == 0
            ? new ReviewQueue.Page(List.of(), null)
            : reviews.list(actor, "mine", page.submissions());
    var todos =
        cursor == null || page.expiryPage() > 0
            ? governance.list(actor, "pending", page.expiryPage(), 20)
            : new GovernanceTodoService.Result(clock.instant(), 0, 0, 20, List.of());
    var mentions = comments.inbox(actor, page.mentions());
    var accessIncoming =
        page.approvals() == 0
            ? new LibraryAccessRequestService.Page(List.of(), null)
            : access.incoming(actor, page.approvals());
    var accessMine =
        page.results() == 0
            ? new LibraryAccessRequestService.Page(List.of(), null)
            : access.mine(actor, page.results());
    var readSet = new java.util.HashSet<String>();
    var items = new ArrayList<Notice>();
    if (cursor == null) {
      Long failureId = connector.pendingFailureId(actor);
      if (failureId != null) {
        items.add(
            new Notice(
                key("connector-failed:" + failureId),
                "SYNC_FAILED",
                "数据源同步失败",
                "请在数据源连接器中核对最近一次同步记录。",
                null,
                null,
                null,
                false));
      }
      for (var item : reviewReminders.incoming(actor)) {
        String key =
            key(
                "review-reminder:"
                    + item.documentId()
                    + ":"
                    + item.revision()
                    + ":"
                    + item.sequence()
                    + ":"
                    + item.sourceVersion());
        items.add(
            new Notice(
                key,
                "REVIEW_REMINDER",
                item.title(),
                (item.revision() > 0 ? "修订 V" + item.revision() + " · " : "")
                    + "提交人或知识库管理者提醒处理审核 · "
                    + java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                        .withZone(java.time.ZoneId.of("Asia/Shanghai"))
                        .format(item.sentAt()),
                item.documentId(),
                item.revision(),
                null,
                false));
      }
      for (var item : tasks.terminalForActor(actor)) {
        String key = key("parse:" + item.id() + ":" + item.version() + ":" + item.state());
        items.add(
            new Notice(
                key,
                "PARSE_RESULT",
                item.title(),
                (item.revisionNumber() > 0 ? "修订 V" + item.revisionNumber() + " · " : "")
                    + ("SUCCEEDED".equals(item.state()) ? "解析完成，可查看资料" : "解析未完成，请查看处理任务"),
                item.documentId(),
                item.revisionNumber(),
                null,
                false));
      }
    }
    for (var item : incoming.items()) {
      String key = key("review:" + item);
      items.add(
          new Notice(
              key,
              "REVIEW",
              item.title(),
              item.library() + " · 待审核",
              item.documentId(),
              item.revision(),
              null,
              readSet.contains(key)));
    }
    var returned = mine.items().stream().filter(i -> "DRAFT".equals(i.state())).toList();
    for (var item : returned) {
      String key = key("returned:" + item);
      items.add(
          new Notice(
              key,
              "RETURNED",
              item.title(),
              "已退回 · " + (item.reason() == null ? "请修改后重新提交" : item.reason()),
              item.documentId(),
              item.revision(),
              null,
              readSet.contains(key)));
    }
    for (var item : todos.items()) {
      String key =
          key("governance:" + item.documentId() + ":" + item.expiresAt() + ":" + item.stage());
      items.add(
          new Notice(
              key,
              "GOVERNANCE",
              item.title(),
              item.libraryName()
                  + " · "
                  + ("EXPIRED".equals(item.stage()) ? "已到期" : "即将到期")
                  + (item.deliveredAt() == null
                      ? ""
                      : " · 提醒时间 "
                          + java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                              .withZone(java.time.ZoneId.of("Asia/Shanghai"))
                              .format(item.deliveredAt())),
              item.documentId(),
              0L,
              null,
              readSet.contains(key)));
    }
    // A mention intentionally exposes no document title until opening rechecks access.
    for (var item : mentions.items()) {
      String key = key("mention:" + item.id());
      items.add(
          new Notice(
              key,
              "MENTION",
              "有人在评论中提及你",
              item.createdAt().toString(),
              null,
              null,
              item.id(),
              readSet.contains(key)));
    }
    for (var item : accessIncoming.items()) {
      String key = key("access-request:" + item.id() + ":" + item.version());
      items.add(
          new Notice(
              key,
              "ACCESS_REQUEST",
              item.applicantName() + "申请访问",
              item.libraryName() + " · 待审批",
              null,
              null,
              null,
              false,
              item.id(),
              item.libraryId()));
    }
    var resultLabels =
        java.util.Map.of("APPROVED", "已批准", "REJECTED", "已拒绝", "REVOKED", "已撤销", "EXPIRED", "已到期");
    for (var item : accessMine.items()) {
      if (!resultLabels.containsKey(item.state())) continue;
      String key = key("access-result:" + item.id() + ":" + item.version() + ":" + item.state());
      String state = resultLabels.get(item.state());
      items.add(
          new Notice(
              key,
              "ACCESS_RESULT",
              "访问申请" + state,
              item.libraryName() + " · " + state,
              null,
              null,
              null,
              false,
              item.id(),
              item.libraryId()));
    }
    if (!items.isEmpty()) {
      var arguments = new ArrayList<Object>();
      arguments.add(user);
      items.forEach(item -> arguments.add(item.key()));
      readSet.addAll(
          jdbc.query(
              "SELECT notification_key FROM workspace_notification_read WHERE user_id=? AND"
                  + " notification_key IN ("
                  + String.join(",", java.util.Collections.nCopies(items.size(), "?"))
                  + ")",
              (row, index) -> row.getString(1),
              arguments.toArray()));
    }
    var visible =
        items.stream()
            .map(
                item ->
                    new Notice(
                        item.key(),
                        item.kind(),
                        item.title(),
                        item.detail(),
                        item.documentId(),
                        item.revision(),
                        item.mentionId(),
                        readSet.contains(item.key()),
                        item.accessRequestId(),
                        item.libraryId()))
            .toList();
    user(actor);
    return new Result(
        Instant.now(clock),
        incoming.items().size(),
        incoming.nextBefore() != null,
        returned.size(),
        mine.nextBefore() != null,
        todos.total(),
        mentions.items().size(),
        mentions.nextBefore() != null,
        accessIncoming.items().size(),
        accessIncoming.nextBefore() != null,
        visible,
        Cursor.next(
            incoming.nextBefore(),
            mine.nextBefore(),
            mentions.nextBefore(),
            accessIncoming.nextBefore(),
            accessMine.nextBefore(),
            (long) (page.expiryPage() + 1) * todos.size() < todos.total()
                ? page.expiryPage() + 1
                : 0));
  }

  public void markRead(String actor, String key) {
    markRead(actor, key, null);
  }

  public void markRead(String actor, String key, String cursor) {
    long user = user(actor);
    if (get(actor, cursor).items().stream().noneMatch(i -> i.key().equals(key)))
      throw ApiException.hidden();
    try {
      jdbc.update(
          "INSERT INTO workspace_notification_read(user_id,notification_key,read_at) VALUES"
              + " (?,?,?)",
          user,
          key,
          java.sql.Timestamp.from(Instant.now(clock)));
    } catch (DuplicateKeyException ignored) {
      /* Idempotent acknowledgement. */
    }
    user(actor);
  }

  private static String key(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException(error);
    }
  }
}
