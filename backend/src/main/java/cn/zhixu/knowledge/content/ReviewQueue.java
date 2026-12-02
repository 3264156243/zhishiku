package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReviewQueue {
  public record Entry(
      long documentId,
      long revision,
      String title,
      String filename,
      String library,
      String submitter,
      String state,
      String reason,
      long changeVersion) {}

  public record Page(List<Entry> items, Long nextBefore) {}

  public record Guidance(List<String> reviewers, String reason) {}

  private static final String DOCUMENT_ROWS =
      """
      SELECT d.id AS document_id, 0 AS revision_number, d.title, d.filename,
             l.name AS library_name, u.display_name, d.status AS review_state, d.review_reason, d.version AS change_version
      FROM knowledge_document d JOIN knowledge_library l ON l.id=d.library_id
      JOIN app_user u ON u.id=d.author_id
      """;
  private static final String REVISION_ROWS =
      """
      SELECT d.id AS document_id, r.revision_number, d.title, r.filename,
             l.name AS library_name, u.display_name, r.state AS review_state, r.review_reason, r.version AS change_version
      FROM knowledge_document d JOIN knowledge_library l ON l.id=d.library_id
      JOIN document_revision r ON r.document_id=d.id
      JOIN app_user u ON u.id=r.creator_id
      """;

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final ContentRepository content;

  public ReviewQueue(JdbcTemplate jdbc, AccountService accounts, ContentRepository content) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.content = content;
  }

  public Page list(String actor, String view, long before) {
    long user = user(actor);
    boolean mine = "mine".equals(view);
    boolean manage = "manage".equals(view);
    if ((!mine && !manage && !"incoming".equals(view)) || before < 1)
      throw new ApiException(400, "审核范围或分页参数无效");
    String membership = " JOIN " + LibraryMembershipSql.FOR_USER + " m ON m.library_id=l.id ";
    String common =
        " WHERE l.state='ACTIVE' AND d.deleted_at IS NULL AND d.id<? AND " + ContentRepository.ACL;
    String initial = predicate(mine, "d.status", "d.author_id", "d.review_reason");
    String revision = predicate(mine, "r.state", "r.creator_id", "r.review_reason");
    if (manage) {
      initial = " AND m.can_manage=TRUE AND d.status='PENDING'";
      revision = " AND m.can_manage=TRUE AND r.state='PENDING'";
    } else if (!mine) {
      initial += " AND " + ReviewWorkflowService.allows("d.id", "0", "m.user_id");
      revision += " AND " + ReviewWorkflowService.allows("d.id", "r.revision_number", "m.user_id");
    }
    var rows =
        jdbc.query(
            "SELECT * FROM ("
                + DOCUMENT_ROWS
                + membership
                + common
                + initial
                + " UNION ALL "
                + REVISION_ROWS
                + membership
                + common
                + " AND r.purged_at IS NULL AND d.status='PUBLISHED' "
                + revision
                + ") review_items ORDER BY document_id DESC, revision_number DESC LIMIT 21",
            (row, index) ->
                new Entry(
                    row.getLong("document_id"),
                    row.getLong("revision_number"),
                    row.getString("title"),
                    row.getString("filename"),
                    row.getString("library_name"),
                    row.getString("display_name"),
                    row.getString("review_state"),
                    row.getString("review_reason"),
                    row.getLong("change_version")),
            user,
            user,
            before,
            user,
            user,
            before);
    user(actor);
    var visible = rows.stream().limit(20).toList();
    return new Page(visible, rows.size() > 20 ? visible.getLast().documentId() : null);
  }

  private static String predicate(boolean mine, String state, String author, String reason) {
    if (mine)
      return " AND "
          + author
          + "=m.user_id AND ("
          + state
          + "='PENDING' OR ("
          + state
          + "='DRAFT' AND "
          + reason
          + " IS NOT NULL))";
    return " AND (m.member_role='OWNER' OR COALESCE(m.can_review,m.member_role='REVIEWER')) AND "
        + author
        + "<>m.user_id AND "
        + state
        + "='PENDING'";
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Guidance guidance(String actor, long document, long revision) {
    if (document < 1 || revision < 0) throw new ApiException(400, "审核目标无效");
    long user = user(actor);
    content.requireReadable(document, user);
    content.lock(content.metadata(document).libraryId());
    content.requireReadable(document, user);
    String fields = revision == 0 ? "d.review_reason" : "r.review_reason";
    String join = revision == 0 ? "" : " JOIN document_revision r ON r.document_id=d.id";
    String eligibility =
        revision == 0
            ? "d.author_id=? AND d.status IN ('DRAFT','PENDING')"
            : "r.creator_id=? AND r.state IN ('DRAFT','PENDING') AND r.purged_at IS NULL"
                + " AND d.status='PUBLISHED' AND r.revision_number=?";
    Object[] arguments =
        revision == 0 ? new Object[] {document, user} : new Object[] {document, user, revision};
    var reasons =
        jdbc.query(
            "SELECT "
                + fields
                + " FROM knowledge_document d"
                + join
                + " WHERE d.id=? AND "
                + eligibility,
            (row, index) -> row.getString(1),
            arguments);
    if (reasons.isEmpty()) throw ApiException.hidden();
    var names =
        jdbc.query(
            """
            SELECT a.display_name FROM knowledge_document d
            JOIN knowledge_library l ON l.id=d.library_id
            JOIN library_member m ON m.library_id=d.library_id JOIN app_user a ON a.id=m.user_id
            WHERE d.id=? AND l.state='ACTIVE' AND d.deleted_at IS NULL
              AND (m.member_role='OWNER' OR COALESCE(m.can_review,m.member_role='REVIEWER')) AND m.user_id<>?
              AND a.enabled=TRUE AND a.must_change_password=FALSE AND
            """
                + ContentRepository.ACL
                + " AND "
                + ReviewWorkflowService.allows("d.id", "?", "m.user_id")
                + " ORDER BY a.display_name,a.id LIMIT 20",
            (row, index) -> row.getString(1),
            document,
            user,
            revision);
    content.requireReadable(document, user(actor));
    return new Guidance(names, reasons.getFirst());
  }

  private long user(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    return account.id();
  }

  static String rejectionReason(String action, String reason) {
    if (reason == null) return null;
    if (!"reject".equals(action) || reason.isBlank() || reason.strip().length() > 500)
      throw new ApiException(400, "退回原因需填写1至500字符");
    return reason.strip();
  }
}
