package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.ToLongFunction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class DocumentCommentService {
  public record Comment(
      long id, String author, String displayName, String body, Instant createdAt) {}

  public record Notice(long id, Instant createdAt) {}

  public record Target(long documentId, long commentId) {}

  public record Page<T>(List<T> items, Long nextBefore) {}

  private static final int PAGE_SIZE = 20;
  private static final String COMMENTS =
      """
      SELECT c.id,u.username,u.display_name,c.body,c.created_at
      FROM document_comment c JOIN app_user u ON u.id=c.author_id
      """;

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final Clock clock;

  public DocumentCommentService(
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

  public Page<Comment> list(String actor, long document, long before) {
    readableLocked(actor, document);
    var comments =
        jdbc.query(
            COMMENTS + " WHERE c.document_id=? AND c.id<? ORDER BY c.id DESC LIMIT ?",
            (r, index) -> comment(r),
            document,
            before,
            PAGE_SIZE + 1);
    content.requireReadable(document, user(actor));
    return page(comments, Comment::id);
  }

  public Comment read(String actor, long document, long id) {
    readableLocked(actor, document);
    var result =
        jdbc
            .query(
                COMMENTS + " WHERE c.document_id=? AND c.id=?",
                (r, index) -> comment(r),
                document,
                id)
            .stream()
            .findFirst()
            .orElseThrow(ApiException::hidden);
    content.requireReadable(document, user(actor));
    return result;
  }

  public long create(String actor, long document, String body, List<String> recipients) {
    var target = readableLocked(actor, document);
    content.requireWritable(target.libraryId());
    long author = user(actor);
    String message = body.strip();
    if (message.isEmpty() || message.length() > 2000)
      throw new ApiException(400, "评论须为 1 至 2000 个字符");

    var members = new LinkedHashSet<Long>();
    for (String username : recipients) {
      long recipient =
          jdbc
              .query(
                  """
                  SELECT id FROM app_user WHERE username=? AND id<>? AND enabled=TRUE
                    AND must_change_password=FALSE
                  """,
                  (r, index) -> r.getLong(1),
                  username,
                  author)
              .stream()
              .findFirst()
              .orElseThrow(DocumentCommentService::invalidRecipient);
      try {
        content.requireReadable(document, recipient);
      } catch (ApiException denied) {
        if (denied.status != 404) throw denied;
        throw invalidRecipient();
      }
      members.add(recipient);
    }

    Timestamp now = Timestamp.from(clock.instant());
    long id =
        content.insert(
            "INSERT INTO document_comment(document_id,author_id,body,created_at) VALUES (?,?,?,?)",
            document,
            author,
            message,
            now);
    for (long recipient : members) {
      jdbc.update(
          "INSERT INTO comment_mention(comment_id,recipient_id,created_at) VALUES (?,?,?)",
          id,
          recipient,
          now);
    }
    content.requireReadable(document, user(actor));
    audit.record(actor, "DOCUMENT_COMMENT_CREATED", "DOCUMENT_COMMENT", id);
    return id;
  }

  public Page<Notice> inbox(String actor, long before) {
    var notices =
        jdbc.query(
            """
            SELECT id,created_at FROM comment_mention WHERE recipient_id=? AND id<?
            ORDER BY id DESC LIMIT ?
            """,
            (r, index) -> new Notice(r.getLong(1), r.getTimestamp(2).toInstant()),
            user(actor),
            before,
            PAGE_SIZE + 1);
    return page(notices, Notice::id);
  }

  public Target openNotice(String actor, long notice) {
    var target =
        jdbc
            .query(
                """
                SELECT c.document_id,c.id FROM comment_mention m JOIN document_comment c ON c.id=m.comment_id
                WHERE m.id=? AND m.recipient_id=?
                """,
                (r, index) -> new Target(r.getLong(1), r.getLong(2)),
                notice,
                user(actor))
            .stream()
            .findFirst()
            .orElseThrow(ApiException::hidden);
    readableLocked(actor, target.documentId());
    // Permanent removal of the comment/document cascades to its notice.
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM comment_mention WHERE id=? AND recipient_id=?",
            Long.class,
            notice,
            user(actor))
        != 1L) throw ApiException.hidden();
    content.requireReadable(target.documentId(), user(actor));
    return target;
  }

  private ContentRepository.Document readableLocked(String actor, long document) {
    long reader = user(actor);
    content.requireReadable(document, reader);
    var target = content.metadata(document);
    content.lock(target.libraryId());
    var current = content.metadata(document);
    if (!"PUBLISHED".equals(current.status()) || !"READY".equals(current.parseState()))
      throw ApiException.hidden();
    content.requireReadable(document, user(actor));
    return current;
  }

  private long user(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.hidden();
    return account.id();
  }

  private static ApiException invalidRecipient() {
    return new ApiException(400, "有提及账号无法接收通知，请检查账号和资料阅读权限");
  }

  private static Comment comment(ResultSet row) throws SQLException {
    return new Comment(
        row.getLong(1),
        row.getString(2),
        row.getString(3),
        row.getString(4),
        row.getTimestamp(5).toInstant());
  }

  private static <T> Page<T> page(List<T> items, ToLongFunction<T> key) {
    var visible = List.copyOf(items.subList(0, Math.min(items.size(), PAGE_SIZE)));
    return new Page<>(
        visible, items.size() > PAGE_SIZE ? key.applyAsLong(visible.getLast()) : null);
  }
}
