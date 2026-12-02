package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReviewWorkflowService {
  public record Person(long id, String name) {}

  public record Assignment(Long reviewerId, long round, long version) {}

  public record State(
      long sourceVersion,
      String state,
      long assignmentVersion,
      long round,
      Long reviewerId,
      String reviewerName,
      boolean reviewerAvailable,
      boolean canDecide,
      boolean canTransfer) {}

  public record Event(
      long id,
      long round,
      String action,
      String actorName,
      String reviewerName,
      String reason,
      long sourceVersion,
      java.time.Instant createdAt) {}

  public record History(List<Event> items, Long nextBefore) {}

  private record Target(long library, long creator, long version, String state, boolean ready) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;

  public ReviewWorkflowService(
      JdbcTemplate jdbc, ContentRepository content, AccountService accounts, AuditService audit) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
  }

  /** Fixed internal SQL expressions only. Missing legacy rows mean public review. */
  public static String allows(String document, String revision, String user) {
    return "NOT EXISTS (SELECT 1 FROM document_review_assignment review_assignment WHERE"
        + " review_assignment.document_id="
        + document
        + " AND review_assignment.revision_number="
        + revision
        + " AND review_assignment.reviewer_id IS NOT NULL AND review_assignment.reviewer_id<>"
        + user
        + ")";
  }

  public Assignment assignment(long document, long revision) {
    return jdbc
        .query(
            "SELECT reviewer_id,round_number,version FROM document_review_assignment WHERE"
                + " document_id=? AND revision_number=? FOR UPDATE",
            (r, i) -> new Assignment(r.getObject(1, Long.class), r.getLong(2), r.getLong(3)),
            document,
            revision)
        .stream()
        .findFirst()
        .orElse(new Assignment(null, 0, 0));
  }

  private long user(String actor) {
    var a = accounts.require(actor);
    if (a.mustChangePassword()) throw ApiException.forbidden();
    return a.id();
  }

  private Target target(String actor, long document, long revision) {
    if (document < 1 || revision < 0) throw new ApiException(400, "审核目标无效");
    long user = user(actor);
    var d = content.metadata(document);
    content.lock(d.libraryId());
    content.requireReadable(document, user);
    d = content.metadata(document);
    if (revision == 0)
      return new Target(
          d.libraryId(), d.authorId(), d.version(), d.status(), "READY".equals(d.parseState()));
    if (!"PUBLISHED".equals(d.status())) throw ApiException.hidden();
    long library = d.libraryId();
    return jdbc
        .query(
            "SELECT creator_id,version,state,parse_state FROM document_revision WHERE document_id=?"
                + " AND revision_number=? AND purged_at IS NULL",
            (r, i) ->
                new Target(
                    library,
                    r.getLong(1),
                    r.getLong(2),
                    r.getString(3),
                    "READY".equals(r.getString(4))),
            document,
            revision)
        .stream()
        .findFirst()
        .orElseThrow(ApiException::hidden);
  }

  private void participant(String actor, Target t) {
    long user = user(actor);
    if (user != t.creator()
        && !content.has(t.library(), user, "REVIEW")
        && !content.canManage(t.library(), user)) throw ApiException.forbidden();
  }

  private boolean eligible(long document, Target t, Long reviewer) {
    if (reviewer == null) return true;
    if (reviewer < 1 || reviewer == t.creator()) return false;
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM app_user WHERE id=? AND enabled=TRUE AND"
                + " must_change_password=FALSE",
            Integer.class,
            reviewer)
        != 1) return false;
    try {
      if (!content.has(t.library(), reviewer, "REVIEW")) return false;
      content.requireReadable(document, reviewer);
      return true;
    } catch (ApiException unavailable) {
      if (unavailable.status == 403 || unavailable.status == 404) return false;
      throw unavailable;
    }
  }

  private String name(Long reviewer) {
    if (reviewer == null) return null;
    return jdbc
        .query("SELECT display_name FROM app_user WHERE id=?", (r, i) -> r.getString(1), reviewer)
        .stream()
        .findFirst()
        .orElse(null);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public State state(String actor, long document, long revision) {
    var t = target(actor, document, revision);
    participant(actor, t);
    var a = assignment(document, revision);
    long user = user(actor);
    boolean active =
        "ACTIVE"
            .equals(
                jdbc.queryForObject(
                    "SELECT state FROM knowledge_library WHERE id=?", String.class, t.library()));
    return new State(
        t.version(),
        t.state(),
        a.version(),
        a.round(),
        a.reviewerId(),
        name(a.reviewerId()),
        eligible(document, t, a.reviewerId()),
        active
            && t.ready()
            && "PENDING".equals(t.state())
            && user != t.creator()
            && content.has(t.library(), user, "REVIEW")
            && (a.reviewerId() == null || a.reviewerId() == user),
        active && "PENDING".equals(t.state()) && content.canManage(t.library(), user));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<Person> reviewers(String actor, long document, long revision, String query) {
    var t = target(actor, document, revision);
    long user = user(actor);
    if (!content.canManage(t.library(), user)
        && (user != t.creator() || !content.has(t.library(), user, "EDIT")))
      throw ApiException.forbidden();
    if (query == null || query.length() > 80) throw new ApiException(400, "审核人检索词最多80字符");
    return jdbc
        .query(
            "SELECT a.id,a.display_name FROM library_member m JOIN app_user a ON a.id=m.user_id"
                + " WHERE m.library_id=? AND a.id<>? AND a.enabled=TRUE AND"
                + " a.must_change_password=FALSE AND (m.member_role='OWNER' OR"
                + " COALESCE(m.can_review,m.member_role='REVIEWER')) AND a.display_name LIKE ?"
                + " ORDER BY a.id LIMIT 50",
            (r, i) -> new Person(r.getLong(1), r.getString(2)),
            t.library(),
            t.creator(),
            "%" + query + "%")
        .stream()
        .filter(p -> eligible(document, t, p.id()))
        .toList();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void submitted(String actor, long document, long revision, Long reviewer) {
    var t = target(actor, document, revision);
    if (!"PENDING".equals(t.state()) || t.creator() != user(actor)) throw ApiException.conflict();
    if (!eligible(document, t, reviewer)) throw new ApiException(400, "请选择另一位当前有权阅读和审核此资料的成员");
    var old = assignment(document, revision);
    if (old.version() == 0)
      jdbc.update(
          "INSERT INTO"
              + " document_review_assignment(document_id,revision_number,reviewer_id,round_number,version)"
              + " VALUES (?,?,?,1,1)",
          document,
          revision,
          reviewer);
    else
      jdbc.update(
          "UPDATE document_review_assignment SET"
              + " reviewer_id=?,round_number=round_number+1,version=version+1 WHERE document_id=?"
              + " AND revision_number=?",
          reviewer,
          document,
          revision);
    event(actor, document, revision, "SUBMITTED", null, t.version());
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void requireDecision(String actor, long document, long revision) {
    var a = assignment(document, revision);
    if (a.reviewerId() != null && a.reviewerId() != user(actor))
      throw new ApiException(403, "此审核已指定处理人，请由指定审核人处理或联系知识库管理者转交");
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void completed(
      String actor, long document, long revision, String action, String reason, long version) {
    event(actor, document, revision, action.toUpperCase(java.util.Locale.ROOT), reason, version);
  }

  private void event(
      String actor, long document, long revision, String action, String reason, long version) {
    var a = assignment(document, revision);
    jdbc.update(
        "INSERT INTO"
            + " document_review_event(document_id,revision_number,round_number,action,actor_name,reviewer_name,reason,source_version)"
            + " VALUES (?,?,?,?,?,?,?,?)",
        document,
        revision,
        a.round(),
        action,
        accounts.require(actor).displayName(),
        name(a.reviewerId()),
        reason,
        version);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public State transfer(
      String actor,
      long document,
      long revision,
      long sourceVersion,
      long assignmentVersion,
      Long reviewer,
      String reason) {
    var t = target(actor, document, revision);
    if (!content.canManage(t.library(), user(actor))) throw ApiException.forbidden();
    content.requireWritable(t.library());
    if (reason == null || reason.strip().isEmpty() || reason.strip().length() > 500)
      throw new ApiException(400, "转交原因需填写1至500字符");
    var a = assignment(document, revision);
    if (!"PENDING".equals(t.state())
        || t.version() != sourceVersion
        || a.version() != assignmentVersion) throw ApiException.conflict();
    if (Objects.equals(a.reviewerId(), reviewer)) throw new ApiException(400, "请更换审核人或选择公共队列");
    if (!eligible(document, t, reviewer)) throw new ApiException(400, "请选择另一位当前有权阅读和审核此资料的成员");
    if (a.version() == 0)
      jdbc.update(
          "INSERT INTO"
              + " document_review_assignment(document_id,revision_number,reviewer_id,round_number,version)"
              + " VALUES (?,?,?,0,1)",
          document,
          revision,
          reviewer);
    else
      jdbc.update(
          "UPDATE document_review_assignment SET reviewer_id=?,version=version+1 WHERE"
              + " document_id=? AND revision_number=?",
          reviewer,
          document,
          revision);
    event(actor, document, revision, "TRANSFERRED", reason.strip(), sourceVersion);
    audit.record(
        actor,
        "REVIEW_TRANSFERRED",
        revision == 0 ? "DOCUMENT" : "DOCUMENT_REVISION",
        document + ":" + revision);
    return state(actor, document, revision);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public History history(String actor, long document, long revision, long before) {
    var t = target(actor, document, revision);
    participant(actor, t);
    if (before < 1) throw new ApiException(400, "记录分页参数无效");
    var rows =
        jdbc.query(
            "SELECT"
                + " id,round_number,action,actor_name,reviewer_name,reason,source_version,created_at"
                + " FROM document_review_event WHERE document_id=? AND revision_number=? AND id<?"
                + " ORDER BY id DESC LIMIT 21",
            (r, i) ->
                new Event(
                    r.getLong(1),
                    r.getLong(2),
                    r.getString(3),
                    r.getString(4),
                    r.getString(5),
                    r.getString(6),
                    r.getLong(7),
                    r.getTimestamp(8).toInstant()),
            document,
            revision,
            before);
    var visible = rows.stream().limit(20).toList();
    return new History(visible, rows.size() > 20 ? visible.getLast().id() : null);
  }
}
