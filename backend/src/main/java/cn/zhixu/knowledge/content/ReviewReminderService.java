package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReviewReminderService {
  public record Info(
      long version, int recipients, Instant lastSentAt, Instant nextAllowedAt, boolean canRemind) {}

  public record Receipt(boolean sent, Instant lastSentAt, Instant nextAllowedAt, int recipients) {}

  public record Notice(
      long documentId,
      long revision,
      long sequence,
      long sourceVersion,
      String title,
      Instant sentAt) {}

  private record Target(long library, long creator, long version) {}

  private record Previous(Instant sentAt, long sequence, long assignmentVersion, Long reviewer) {}

  private static final Duration COOLDOWN = Duration.ofHours(24);
  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final Clock clock;
  private final ReviewWorkflowService workflow;

  public ReviewReminderService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      AuditService audit,
      Clock clock,
      ReviewWorkflowService workflow) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
    this.clock = clock;
    this.workflow = workflow;
  }

  private long user(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw new ApiException(401, "请重新登录");
    return account.id();
  }

  private Target target(String actor, long document, long revision) {
    if (document < 1 || revision < 0) throw new ApiException(400, "审核目标无效");
    var original = content.metadata(document);
    content.lock(original.libraryId());
    long user = user(actor);
    content.requireReadable(document, user);
    content.requireWritable(original.libraryId());
    var doc = content.metadata(document);
    long creator, version;
    if (revision == 0) {
      if (!doc.status().equals("PENDING") || !doc.parseState().equals("READY"))
        throw new ApiException(409, "资料已不在待审核状态，请刷新");
      creator = doc.authorId();
      version = doc.version();
    } else {
      var rows =
          jdbc.query(
              "SELECT creator_id,version FROM document_revision WHERE document_id=? AND"
                  + " revision_number=? AND state='PENDING' AND parse_state='READY' AND purged_at"
                  + " IS NULL",
              (r, i) -> new long[] {r.getLong(1), r.getLong(2)},
              document,
              revision);
      if (rows.isEmpty() || !doc.status().equals("PUBLISHED") || !doc.parseState().equals("READY"))
        throw new ApiException(409, "修订已不在待审核状态，请刷新");
      creator = rows.getFirst()[0];
      version = rows.getFirst()[1];
    }
    if (!(creator == user && content.has(doc.libraryId(), user, "EDIT"))
        && !content.canManage(doc.libraryId(), user)) throw ApiException.forbidden();
    return new Target(doc.libraryId(), creator, version);
  }

  private int recipients(long document, long creator, long revision) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM knowledge_document d JOIN library_member m ON"
            + " m.library_id=d.library_id JOIN app_user a ON a.id=m.user_id WHERE d.id=? AND"
            + " m.user_id<>? AND a.enabled=TRUE AND a.must_change_password=FALSE AND"
            + " (m.member_role='OWNER' OR COALESCE(m.can_review,m.member_role='REVIEWER')) AND "
            + ContentRepository.ACL
            + " AND "
            + ReviewWorkflowService.allows("d.id", "?", "m.user_id"),
        Integer.class,
        document,
        creator,
        revision);
  }

  private Previous previous(long document, long revision) {
    return jdbc
        .query(
            "SELECT sent_at,sequence_number,assignment_version,recipient_reviewer_id FROM"
                + " document_review_reminder WHERE document_id=? AND revision_number=?",
            (r, i) ->
                new Previous(
                    r.getTimestamp(1).toInstant(),
                    r.getLong(2),
                    r.getLong(3),
                    r.getObject(4, Long.class)),
            document,
            revision)
        .stream()
        .findFirst()
        .orElse(null);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Info info(String actor, long document, long revision) {
    var target = target(actor, document, revision);
    var old = previous(document, revision);
    if (old != null
        && !java.util.Objects.equals(
            old.reviewer(), workflow.assignment(document, revision).reviewerId())) old = null;
    int recipients = recipients(document, target.creator(), revision);
    Instant next = old == null ? null : old.sentAt().plus(COOLDOWN);
    return new Info(
        target.version(),
        recipients,
        old == null ? null : old.sentAt(),
        next,
        recipients > 0 && (next == null || !Instant.now(clock).isBefore(next)));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Receipt remind(String actor, long document, long revision, long expectedVersion) {
    var target = target(actor, document, revision);
    if (expectedVersion < 0) throw new ApiException(400, "审核版本无效");
    if (target.version() != expectedVersion) throw ApiException.conflict();
    int recipients = recipients(document, target.creator(), revision);
    if (recipients == 0) throw new ApiException(409, "当前没有其他有权审核此资料的成员，请先联系知识库负责人");
    var old = previous(document, revision);
    var assignment = workflow.assignment(document, revision);
    long assignmentVersion = assignment.version();
    Instant now = Instant.now(clock);
    if (old != null
        && java.util.Objects.equals(old.reviewer(), assignment.reviewerId())
        && now.isBefore(old.sentAt().plus(COOLDOWN)))
      return new Receipt(false, old.sentAt(), old.sentAt().plus(COOLDOWN), recipients);
    long sender = user(actor);
    if (old == null)
      jdbc.update(
          "INSERT INTO"
              + " document_review_reminder(document_id,revision_number,source_version,sender_id,sequence_number,sent_at,assignment_version,recipient_reviewer_id)"
              + " VALUES (?,?,?,?,1,?,?,?)",
          document,
          revision,
          target.version(),
          sender,
          Timestamp.from(now),
          assignmentVersion,
          assignment.reviewerId());
    else
      jdbc.update(
          "UPDATE document_review_reminder SET"
              + " source_version=?,sender_id=?,sequence_number=sequence_number+1,sent_at=?,assignment_version=?,recipient_reviewer_id=?"
              + " WHERE document_id=? AND revision_number=?",
          target.version(),
          sender,
          Timestamp.from(now),
          assignmentVersion,
          assignment.reviewerId(),
          document,
          revision);
    audit.record(
        actor,
        "REVIEW_REMINDER_SENT",
        revision == 0 ? "DOCUMENT" : "DOCUMENT_REVISION",
        document + ":" + revision);
    return new Receipt(true, now, now.plus(COOLDOWN), recipients);
  }

  public List<Notice> incoming(String actor) {
    long user = user(actor);
    var results =
        jdbc.query(
            """
            SELECT n.document_id,n.revision_number,n.sequence_number,n.source_version,d.title,n.sent_at
            FROM document_review_reminder n JOIN knowledge_document d ON d.id=n.document_id
            JOIN knowledge_library l ON l.id=d.library_id
            LEFT JOIN document_revision r ON r.document_id=d.id AND r.revision_number=n.revision_number
            JOIN
            """
                + LibraryMembershipSql.FOR_USER
                + """
                 m ON m.library_id=l.id
                WHERE l.state='ACTIVE' AND d.deleted_at IS NULL
                  AND (m.member_role='OWNER' OR COALESCE(m.can_review,m.member_role='REVIEWER'))
                  AND ((n.revision_number=0 AND d.status='PENDING' AND d.parse_state='READY' AND d.version=n.source_version AND d.author_id<>m.user_id)
                    OR (n.revision_number>0 AND d.status='PUBLISHED' AND d.parse_state='READY' AND r.state='PENDING' AND r.parse_state='READY' AND r.purged_at IS NULL AND r.version=n.source_version AND r.creator_id<>m.user_id))
                  AND
                """
                + ContentRepository.ACL
                + " AND "
                + ReviewWorkflowService.allows("d.id", "n.revision_number", "m.user_id")
                + " AND n.assignment_version=COALESCE((SELECT a.version FROM"
                + " document_review_assignment a WHERE a.document_id=d.id AND"
                + " a.revision_number=n.revision_number),0) ORDER BY n.sent_at DESC,n.document_id"
                + " DESC,n.revision_number DESC LIMIT 20",
            (r, i) ->
                new Notice(
                    r.getLong(1),
                    r.getLong(2),
                    r.getLong(3),
                    r.getLong(4),
                    r.getString(5),
                    r.getTimestamp(6).toInstant()),
            user,
            user);
    user(actor);
    return results;
  }
}
