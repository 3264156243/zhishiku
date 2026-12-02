package cn.zhixu.knowledge.processing;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.DocumentAccessSql;
import cn.zhixu.knowledge.content.LibraryMembershipSql;
import cn.zhixu.knowledge.content.TextPayloadRepository;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.integration.WebhookService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskService {
  public record Lease(
      long id,
      long documentId,
      long libraryId,
      long actorId,
      String objectKey,
      String format,
      String token,
      int attempts,
      int maxAttempts,
      long revisionNumber) {}

  public record Task(
      long id,
      long documentId,
      long libraryId,
      String title,
      String filename,
      String state,
      int attempts,
      int maxAttempts,
      long version,
      String errorMessage,
      Instant nextAttemptAt,
      Instant updatedAt,
      String libraryState,
      long revisionNumber,
      boolean canRetry,
      boolean canCancel,
      boolean hasReport) {}

  public record ParseReport(Task task, List<ParserClient.PageResult> pages, boolean collected) {}

  private static final String TARGET_JOINS =
      """
      FROM document_task t JOIN knowledge_document d ON d.id=t.document_id
      JOIN knowledge_library l ON l.id=d.library_id
      LEFT JOIN document_revision r ON r.document_id=d.id AND r.revision_number=t.revision_number
      """;
  private static final String ACL = DocumentAccessSql.allowed("d", "u.id");
  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final ObjectMapper mapper;
  private final TextPayloadRepository payloads;
  private final WebhookService webhooks;

  public TaskService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      AuditService audit,
      ObjectMapper mapper,
      TextPayloadRepository payloads,
      WebhookService webhooks) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
    this.mapper = mapper;
    this.payloads = payloads;
    this.webhooks = webhooks;
  }

  public List<Task> list(String actor) {
    return visibleTasks(actor, null);
  }

  public Task initialForDocument(String actor, long document) {
    return visibleTasks(actor, document).stream().findFirst().orElse(null);
  }

  private List<Task> visibleTasks(String actor, Long document) {
    return visibleTasks(actor, document, null, false);
  }

  public List<Task> terminalForActor(String actor) {
    return visibleTasks(actor, null, null, true);
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public ParseReport report(String actor, long id) {
    var task =
        visibleTasks(actor, null, id, false).stream().findFirst().orElseThrow(ApiException::hidden);
    content.lock(task.libraryId());
    task =
        visibleTasks(actor, null, id, false).stream().findFirst().orElseThrow(ApiException::hidden);
    String json =
        jdbc.queryForObject(
            "SELECT page_report_json FROM document_task WHERE id=?", String.class, id);
    try {
      var pages =
          json == null
              ? List.<ParserClient.PageResult>of()
              : mapper.readValue(
                  json,
                  new com.fasterxml.jackson.core.type.TypeReference<
                      List<ParserClient.PageResult>>() {});
      return new ParseReport(task, pages, json != null);
    } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
      throw new IllegalStateException("Cannot read stored parsing report", invalid);
    }
  }

  private List<Task> visibleTasks(String actor, Long document, Long task, boolean terminalMine) {
    long user = accounts.require(actor).id();
    var args = new java.util.ArrayList<Object>(List.of(user, user));
    if (document != null) args.add(document);
    if (task != null) args.add(task);
    return jdbc.query(
        """
        SELECT t.id,d.id,d.library_id,d.title,t.source_filename,t.state,t.attempts,t.max_attempts,t.version,
          t.error_message,t.next_attempt_at,t.updated_at,l.state,t.revision_number,
          (m.member_role='OWNER' OR COALESCE(m.can_edit,m.member_role IN ('EDITOR','REVIEWER'))) AS action_allowed,
          CASE WHEN t.revision_number=0 THEN d.status='DRAFT'
            ELSE r.state='DRAFT' AND r.purged_at IS NULL AND d.status='PUBLISHED' AND d.parse_state='READY'
          END AS target_writable,t.page_report_json IS NOT NULL AS has_report
        """
            + TARGET_JOINS
            + """
            JOIN
            """
            + LibraryMembershipSql.FOR_USER
            + """
             m ON m.library_id=l.id
            JOIN app_user u ON u.id=m.user_id
            WHERE l.state<>'DELETED' AND d.deleted_at IS NULL AND (t.revision_number=0 OR r.purged_at IS NULL)
              AND (COALESCE(r.creator_id,d.author_id)=u.id OR (m.member_role='OWNER' OR COALESCE(m.can_review,m.member_role='REVIEWER') OR COALESCE(m.can_manage,FALSE) OR u.system_role='ADMIN')) AND
            """
            + ACL
            + (document == null ? "" : " AND d.id=? AND t.revision_number=0")
            + (task == null ? "" : " AND t.id=?")
            + (terminalMine
                ? " AND t.state IN ('SUCCEEDED','FAILED') AND (t.actor_id=u.id OR"
                      + " COALESCE(r.creator_id,d.author_id)=u.id) ORDER BY t.updated_at DESC,t.id"
                      + " DESC LIMIT 20"
                : " ORDER BY t.id DESC LIMIT 100"),
        (row, index) ->
            new Task(
                row.getLong(1),
                row.getLong(2),
                row.getLong(3),
                row.getString(4),
                row.getString(5),
                row.getString(6),
                row.getInt(7),
                row.getInt(8),
                row.getLong(9),
                row.getString(10),
                row.getTimestamp(11).toInstant(),
                row.getTimestamp(12).toInstant(),
                row.getString(13),
                row.getLong(14),
                row.getBoolean(15)
                    && row.getBoolean(16)
                    && row.getString(13).equals("ACTIVE")
                    && List.of("FAILED", "CANCELLED").contains(row.getString(6)),
                row.getBoolean(15)
                    && List.of("QUEUED", "RUNNING", "RETRY_WAIT").contains(row.getString(6)),
                row.getBoolean(17)),
        args.toArray());
  }

  private Lease load(long id) {
    var rows =
        jdbc.query(
            """
            SELECT t.id,d.id,d.library_id,t.actor_id,t.source_object_key,t.format,t.lease_token,
              t.attempts,t.max_attempts,t.revision_number
            """
                + TARGET_JOINS
                + " WHERE t.id=?",
            (row, index) ->
                new Lease(
                    row.getLong(1),
                    row.getLong(2),
                    row.getLong(3),
                    row.getLong(4),
                    row.getString(5),
                    row.getString(6),
                    row.getString(7),
                    row.getInt(8),
                    row.getInt(9),
                    row.getLong(10)),
            id);
    if (rows.isEmpty()) throw ApiException.hidden();
    return rows.getFirst();
  }

  private Lease manage(String actor, long id) {
    Lease initial = load(id);
    content.lock(initial.libraryId());
    Lease target = load(id);
    long user = accounts.require(actor).id();
    content.requireReadable(target.documentId(), user);
    String role = content.role(target.libraryId(), user);
    long creator =
        target.revisionNumber() == 0
            ? content.metadata(target.documentId()).authorId()
            : jdbc.queryForObject(
                "SELECT creator_id FROM document_revision WHERE document_id=? AND"
                    + " revision_number=?",
                Long.class,
                target.documentId(),
                target.revisionNumber());
    if (!content.has(target.libraryId(), user, "EDIT")
        || (creator != user
            && !content.has(target.libraryId(), user, "REVIEW")
            && !content.canManage(target.libraryId(), user))) throw ApiException.forbidden();
    return target;
  }

  private boolean targetWritable(Lease target) {
    if (target.revisionNumber() == 0)
      return "DRAFT".equals(content.metadata(target.documentId()).status());
    return jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM document_revision r JOIN knowledge_document d ON d.id=r.document_id
            WHERE r.document_id=? AND r.revision_number=? AND r.state='DRAFT' AND r.purged_at IS NULL AND d.status='PUBLISHED' AND d.parse_state='READY'
            """,
            Long.class,
            target.documentId(),
            target.revisionNumber())
        == 1;
  }

  @Transactional
  public void retry(String actor, long id, long version) {
    Lease target = manage(actor, id);
    content.requireWritable(target.libraryId());
    if (!targetWritable(target)) throw new ApiException(409, "资料或修订已变更，无法重新处理");
    if (jdbc.update(
            """
            UPDATE document_task SET state='QUEUED',attempts=0,actor_id=?,version=version+1,
              lease_token=NULL,lease_until=NULL,next_attempt_at=CURRENT_TIMESTAMP(6),error_code=NULL,
              error_message=NULL,page_report_json=NULL,updated_at=CURRENT_TIMESTAMP(6)
            WHERE id=? AND version=? AND state IN ('FAILED','CANCELLED')
            """,
            accounts.require(actor).id(),
            id,
            version)
        != 1) throw ApiException.conflict();
    state(target, "QUEUED");
    audit.record(actor, "PARSE_RETRIED", "DOCUMENT", target.documentId());
  }

  @Transactional
  public void cancel(String actor, long id, long version) {
    Lease target = manage(actor, id);
    if (jdbc.update(
            """
            UPDATE document_task SET state='CANCELLED',version=version+1,lease_token=NULL,lease_until=NULL,
              error_code='CANCELLED',error_message='任务已由有权限成员取消',updated_at=CURRENT_TIMESTAMP(6)
            WHERE id=? AND version=? AND state IN ('QUEUED','RUNNING','RETRY_WAIT')
            """,
            id,
            version)
        != 1) throw ApiException.conflict();
    state(target, "CANCELLED");
    audit.record(actor, "PARSE_CANCELLED", "DOCUMENT", target.documentId());
  }

  @Transactional
  public Lease claim() {
    var candidates =
        jdbc.query(
            """
            SELECT t.id,d.library_id
            """
                + TARGET_JOINS
                + """
                WHERE l.state='ACTIVE' AND d.deleted_at IS NULL AND
                  ((t.state IN ('QUEUED','RETRY_WAIT') AND t.next_attempt_at<=CURRENT_TIMESTAMP(6))
                   OR (t.state='RUNNING' AND t.lease_until<CURRENT_TIMESTAMP(6))) ORDER BY t.id LIMIT 1
                """,
            (row, index) -> new long[] {row.getLong(1), row.getLong(2)});
    if (candidates.isEmpty()) return null;
    long id = candidates.getFirst()[0];
    content.lock(candidates.getFirst()[1]);
    if (jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM document_task t JOIN knowledge_document d ON d.id=t.document_id
            JOIN knowledge_library l ON l.id=d.library_id WHERE t.id=? AND l.state='ACTIVE' AND d.deleted_at IS NULL
            """,
            Long.class,
            id)
        != 1) return null;
    String token = UUID.randomUUID().toString();
    int changed =
        jdbc.update(
            """
            UPDATE document_task SET state='RUNNING',attempts=attempts+1,version=version+1,
              lease_token=?,lease_until=?,updated_at=CURRENT_TIMESTAMP(6)
            WHERE id=? AND attempts<max_attempts AND
              ((state IN ('QUEUED','RETRY_WAIT') AND next_attempt_at<=CURRENT_TIMESTAMP(6))
               OR (state='RUNNING' AND lease_until<CURRENT_TIMESTAMP(6)))
            """,
            token,
            Timestamp.from(Instant.now().plusSeconds(180)),
            id);
    if (changed == 0) {
      int exhausted =
          jdbc.update(
              """
              UPDATE document_task SET state='FAILED',lease_token=NULL,lease_until=NULL,error_code='RETRY_LIMIT',
                error_message='自动处理次数已达到上限',version=version+1,updated_at=CURRENT_TIMESTAMP(6)
              WHERE id=? AND attempts>=max_attempts AND
                (state IN ('QUEUED','RETRY_WAIT') OR (state='RUNNING' AND lease_until<CURRENT_TIMESTAMP(6)))
              """,
              id);
      if (exhausted == 1) {
        var failed = load(id);
        state(failed, "FAILED");
        if (failed.revisionNumber() == 0)
          webhooks.enqueue(
              failed.libraryId(), failed.documentId(), WebhookService.Kind.DOCUMENT_PARSE_FAILED);
      }
      return null;
    }
    Lease lease = load(id);
    if (!authorized(lease)) {
      deferOrCancel(lease);
      return null;
    }
    state(lease, "RUNNING");
    return lease;
  }

  private boolean leaseActive(Lease lease) {
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_task WHERE id=? AND state='RUNNING' AND lease_token=?",
            Long.class,
            lease.id(),
            lease.token())
        == 1;
  }

  public boolean active(Lease lease) {
    return leaseActive(lease) && authorized(lease);
  }

  private boolean authorized(Lease lease) {
    long allowed =
        jdbc.queryForObject(
            """
            SELECT COUNT(*)
            """
                + TARGET_JOINS
                + """
                JOIN
                """
                + LibraryMembershipSql.FOR_USER
                + """
                 m ON m.library_id=l.id
                JOIN app_user u ON u.id=m.user_id
                WHERE t.id=? AND u.enabled=TRUE AND u.must_change_password=FALSE AND l.state='ACTIVE'
                  AND d.deleted_at IS NULL AND (m.member_role='OWNER' OR COALESCE(m.can_edit,m.member_role IN ('EDITOR','REVIEWER')))
                  AND (COALESCE(r.creator_id,d.author_id)=u.id OR (m.member_role='OWNER' OR COALESCE(m.can_review,m.member_role='REVIEWER') OR COALESCE(m.can_manage,FALSE) OR u.system_role='ADMIN')) AND
                """
                + ACL,
            Long.class,
            lease.actorId(),
            lease.actorId(),
            lease.id());
    return allowed == 1 && targetWritable(lease);
  }

  private void state(Lease lease, String state) {
    if (lease.revisionNumber() == 0) {
      jdbc.update(
          "UPDATE knowledge_document SET parse_state=?,version=version+1 WHERE id=? AND"
              + " parse_state<>'READY'",
          state,
          lease.documentId());
    } else {
      jdbc.update(
          "UPDATE document_revision SET parse_state=?,version=version+1 WHERE document_id=? AND"
              + " revision_number=? AND state='DRAFT' AND parse_state<>'READY'",
          state,
          lease.documentId(),
          lease.revisionNumber());
    }
  }

  @Transactional
  public void succeed(Lease lease, ParserClient.Result result) {
    content.lock(lease.libraryId());
    if (!leaseActive(lease)) return;
    if (!authorized(lease)) {
      deferOrCancel(lease);
      return;
    }
    try {
      ParserClient.validate(result, lease.format());
      String report = result.pages() == null ? null : mapper.writeValueAsString(result.pages());
      if (result.partial()) {
        long failed = result.pages().stream().filter(page -> "FAILED".equals(page.state())).count();
        jdbc.update(
            "UPDATE document_task SET"
                + " state='FAILED',version=version+1,lease_token=NULL,lease_until=NULL,error_code='PARTIAL_PAGES',error_message=?,page_report_json=?,updated_at=CURRENT_TIMESTAMP(6)"
                + " WHERE id=? AND lease_token=?",
            "共" + result.pages().size() + "页，其中" + failed + "页未完成，请查看页级报告并修复原件后重新导入",
            report,
            lease.id(),
            lease.token());
        state(lease, "FAILED");
        audit.record("processor", "PARSE_PARTIAL_PAGES", "DOCUMENT", lease.documentId());
        if (lease.revisionNumber() == 0)
          webhooks.enqueue(
              lease.libraryId(), lease.documentId(), WebhookService.Kind.DOCUMENT_PARSE_FAILED);
        return;
      }
      String text =
          result.segments().stream()
              .map(segment -> segment.label() + "\n" + segment.text())
              .collect(java.util.stream.Collectors.joining("\n\n"));
      String locations = mapper.writeValueAsString(result.segments());
      String warnings = mapper.writeValueAsString(result.warnings());
      if (lease.revisionNumber() == 0)
        content.parsed(lease.documentId(), text, locations, warnings);
      else {
        String inlineText = payloads.save(lease.documentId(), lease.revisionNumber(), "BODY", text);
        String inlineLocations =
            payloads.save(lease.documentId(), lease.revisionNumber(), "LOCATIONS", locations);
        jdbc.update(
            "UPDATE document_revision SET"
                + " content=?,locations_json=?,warnings_json=?,parse_state='READY',version=version+1"
                + " WHERE document_id=? AND revision_number=? AND state='DRAFT'",
            inlineText,
            inlineLocations,
            warnings,
            lease.documentId(),
            lease.revisionNumber());
      }
      jdbc.update(
          "UPDATE document_task SET"
              + " state='SUCCEEDED',version=version+1,lease_token=NULL,lease_until=NULL,error_code=NULL,error_message=NULL,page_report_json=?,updated_at=CURRENT_TIMESTAMP(6)"
              + " WHERE id=? AND lease_token=?",
          report,
          lease.id(),
          lease.token());
      audit.record("processor", "PARSE_SUCCEEDED", "DOCUMENT", lease.documentId());
      if (lease.revisionNumber() == 0)
        webhooks.enqueue(
            lease.libraryId(), lease.documentId(), WebhookService.Kind.DOCUMENT_PARSE_SUCCEEDED);
    } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
      throw new IllegalStateException("Cannot serialize parser result", failure);
    }
  }

  @Transactional
  public void fail(Lease lease, ParserClient.Failure failure) {
    content.lock(lease.libraryId());
    if (!leaseActive(lease)) return;
    if (!authorized(lease)) {
      deferOrCancel(lease);
      return;
    }
    String next =
        failure.retryable && lease.attempts() < lease.maxAttempts() ? "RETRY_WAIT" : "FAILED";
    jdbc.update(
        """
        UPDATE document_task SET state=?,error_code=?,error_message=?,next_attempt_at=?,lease_token=NULL,
          lease_until=NULL,version=version+1,updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND lease_token=?
        """,
        next,
        failure.code,
        failure.getMessage(),
        Timestamp.from(Instant.now().plusSeconds(1L << lease.attempts())),
        lease.id(),
        lease.token());
    state(lease, next);
    audit.record("processor", "PARSE_" + next, "DOCUMENT", lease.documentId());
    if (lease.revisionNumber() == 0 && next.equals("FAILED"))
      webhooks.enqueue(
          lease.libraryId(), lease.documentId(), WebhookService.Kind.DOCUMENT_PARSE_FAILED);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void pauseArchivedLibrary(long library) {
    // Invoked within the archive transaction, with the library lock already held.
    var running =
        jdbc.query(
            """
            SELECT t.id FROM document_task t JOIN knowledge_document d ON d.id=t.document_id
            WHERE d.library_id=? AND t.state='RUNNING' ORDER BY t.id
            """,
            (row, index) -> row.getLong(1),
            library);
    for (long id : running) deferOrCancel(load(id));
  }

  private void deferOrCancel(Lease lease) {
    String library =
        jdbc.queryForObject(
            "SELECT state FROM knowledge_library WHERE id=?", String.class, lease.libraryId());
    if ("ARCHIVED".equals(library) && targetWritable(lease)) {
      jdbc.update(
          "UPDATE document_task SET"
              + " state='QUEUED',attempts=GREATEST(attempts-1,0),lease_token=NULL,lease_until=NULL,version=version+1,error_message='知识库归档中，恢复活动后继续处理'"
              + " WHERE id=? AND lease_token=?",
          lease.id(),
          lease.token());
      state(lease, "QUEUED");
    } else {
      jdbc.update(
          "UPDATE document_task SET"
              + " state='CANCELLED',lease_token=NULL,lease_until=NULL,version=version+1,error_code='ACCESS_CHANGED',error_message='资料状态或提交人权限已变化，请由有权限成员重新处理'"
              + " WHERE id=? AND lease_token=?",
          lease.id(),
          lease.token());
      state(lease, "CANCELLED");
    }
  }
}
