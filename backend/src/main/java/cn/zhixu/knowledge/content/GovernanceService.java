package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.processing.ParserClient;
import cn.zhixu.knowledge.processing.TaskService;
import cn.zhixu.knowledge.storage.DownloadBody;
import cn.zhixu.knowledge.storage.DownloadBudget;
import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GovernanceService {
  public record Access(boolean restricted, List<Long> userIds, long version) {}

  public record RecycledLibrary(
      long id,
      String name,
      long version,
      Instant deletedAt,
      long usedBytes,
      Instant restoreUntil,
      boolean restorable,
      String restoreState) {}

  public record RecycledDocument(
      long id,
      String title,
      String status,
      long version,
      Instant deletedAt,
      Instant restoreUntil,
      boolean restorable) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final cn.zhixu.knowledge.security.SensitiveOutput masking;
  private final int retentionDays;
  private final cn.zhixu.knowledge.storage.LocalObjectStore storage;
  private final ParserClient parser;
  private final TaskService tasks;
  private final cn.zhixu.knowledge.search.SearchIndexRepository searchIndex;

  public GovernanceService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      AuditService audit,
      cn.zhixu.knowledge.security.SensitiveOutput masking,
      @Value("${knowledge.recycle-retention-days:30}") int retentionDays,
      cn.zhixu.knowledge.storage.LocalObjectStore storage,
      ParserClient parser,
      TaskService tasks,
      cn.zhixu.knowledge.search.SearchIndexRepository searchIndex) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
    this.masking = masking;
    this.retentionDays = retentionDays;
    this.storage = storage;
    this.parser = parser;
    this.tasks = tasks;
    this.searchIndex = searchIndex;
  }

  private long requireOwner(String actor, long library, boolean includeDeleted) {
    long user = accounts.require(actor).id();
    if (!content.canManage(library, user)) throw ApiException.hidden();
    String sql = "SELECT COUNT(*) FROM knowledge_library WHERE id=?";
    if (!includeDeleted) sql += " AND state<>'DELETED'";
    if (jdbc.queryForObject(sql, Long.class, library) != 1) throw ApiException.hidden();
    return user;
  }

  @Transactional
  public void settings(
      String actor, long library, String name, String description, long quotaBytes, long version) {
    settings(actor, library, name, description, quotaBytes, null, version);
  }

  @Transactional
  public void settings(
      String actor,
      long library,
      String name,
      String description,
      long quotaBytes,
      Integer documentLimit,
      long version) {
    content.lock(library);
    requireOwner(actor, library, false);
    content.requireWritable(library);
    String normalized = name.strip();
    if (normalized.isBlank() || normalized.codePointCount(0, normalized.length()) > 100) {
      throw new ApiException(400, "知识库名称需1至100字符");
    }
    long used =
        jdbc.queryForObject(
            "SELECT used_bytes+reserved_bytes FROM knowledge_library WHERE id=?",
            Long.class,
            library);
    if (quotaBytes < used) throw new ApiException(409, "容量配额不能小于当前已用容量，回收站资料仍占用容量");
    if (documentLimit != null && documentLimit > 0) {
      var capacity = content.capacity(library);
      if (documentLimit < capacity.usedDocuments() + capacity.reservedDocuments())
        throw new ApiException(409, "资料数量上限不能小于已入库和上传预留的资料总数");
    }
    if (jdbc.update(
            "UPDATE knowledge_library SET name=?,description=?,quota_bytes=?,"
                + "document_limit=COALESCE(?,document_limit),version=version+1"
                + " WHERE id=? AND version=?",
            normalized,
            description.strip(),
            quotaBytes,
            documentLimit,
            library,
            version)
        != 1) throw ApiException.conflict();
    audit.record(actor, "LIBRARY_SETTINGS_UPDATED", "LIBRARY", library);
  }

  @Transactional
  public ContentRepository.Capacity capacity(String actor, long library) {
    requireOwner(actor, library, false);
    return content.capacity(library);
  }

  @Transactional
  public void lifecycle(String actor, long library, String action, long version) {
    content.lock(library);
    requireOwner(actor, library, true);
    int changed;
    switch (action) {
      case "archive" ->
          changed =
              jdbc.update(
                  "UPDATE knowledge_library SET state='ARCHIVED',version=version+1 WHERE id=? AND"
                      + " version=? AND state='ACTIVE'",
                  library,
                  version);
      case "activate" ->
          changed =
              jdbc.update(
                  "UPDATE knowledge_library SET state='ACTIVE',version=version+1 WHERE id=? AND"
                      + " version=? AND state='ARCHIVED'",
                  library,
                  version);
      case "delete" ->
          changed =
              jdbc.update(
                  "UPDATE knowledge_library SET"
                      + " state_before_delete=state,state='DELETED',deleted_at=CURRENT_TIMESTAMP(6),version=version+1"
                      + " WHERE id=? AND version=? AND state IN ('ACTIVE','ARCHIVED')",
                  library,
                  version);
      case "restore" ->
          changed =
              jdbc.update(
                  "UPDATE knowledge_library SET"
                      + " state=state_before_delete,deleted_at=NULL,version=version+1 WHERE id=?"
                      + " AND version=? AND state='DELETED' AND deleted_at>=?",
                  library,
                  version,
                  restoreCutoff());
      default -> throw new ApiException(400, "不支持的知识库状态操作");
    }
    if (changed != 1) throw new ApiException(409, "知识库状态或版本已变化，也可能已超过可恢复期限");
    if (action.equals("archive")) tasks.pauseArchivedLibrary(library);
    if (action.equals("delete")) {
      cancelTasks(library, null);
      jdbc.update(
          "UPDATE upload_session SET state='CANCELLED' WHERE library_id=? AND state='OPEN'",
          library);
      jdbc.update("UPDATE knowledge_library SET reserved_bytes=0 WHERE id=?", library);
    }
    if (action.equals("delete") || action.equals("restore")) searchIndex.rebuildLibrary(library);
    audit.record(actor, "LIBRARY_" + action.toUpperCase(java.util.Locale.ROOT), "LIBRARY", library);
  }

  public List<RecycledLibrary> recycledLibraries(String actor) {
    long user = accounts.require(actor).id();
    Instant cutoff = restoreCutoff().toInstant();
    return jdbc.query(
        "SELECT l.id,l.name,l.version,l.deleted_at,l.used_bytes,l.state_before_delete FROM"
            + " knowledge_library l WHERE l.state='DELETED' AND EXISTS (SELECT 1 FROM app_user u"
            + " WHERE u.id=? AND (l.library_type<>'PERSONAL' OR l.owner_id=u.id) AND u.enabled=TRUE"
            + " AND u.must_change_password=FALSE AND (u.system_role='ADMIN' OR EXISTS (SELECT 1"
            + " FROM library_member m WHERE m.library_id=l.id AND m.user_id=u.id AND"
            + " (m.member_role='OWNER' OR COALESCE(m.can_manage,FALSE))))) ORDER BY l.deleted_at"
            + " DESC LIMIT 100",
        (row, index) ->
            new RecycledLibrary(
                row.getLong(1),
                row.getString(2),
                row.getLong(3),
                row.getTimestamp(4).toInstant(),
                row.getLong(5),
                row.getTimestamp(4).toInstant().plus(retentionDays, ChronoUnit.DAYS),
                !row.getTimestamp(4).toInstant().isBefore(cutoff),
                row.getString(6)),
        user);
  }

  @Transactional
  public void transferOwner(String actor, long library, long target, long version) {
    content.lock(library);
    requireOwner(actor, library, false);
    content.requireShareableLibrary(library);
    long owner =
        jdbc.queryForObject(
            "SELECT owner_id FROM knowledge_library WHERE id=?", Long.class, library);
    content.requireWritable(library);
    if (target == owner) throw new ApiException(400, "请选择其他成员作为负责人");
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM library_member m JOIN app_user u ON u.id=m.user_id WHERE"
                + " m.library_id=? AND u.id=? AND u.enabled=TRUE",
            Long.class,
            library,
            target)
        != 1) {
      throw new ApiException(400, "新负责人须为本库已启用成员");
    }
    if (jdbc.update(
            "UPDATE knowledge_library SET owner_id=?,version=version+1 WHERE id=? AND version=?",
            target,
            library,
            version)
        != 1) throw ApiException.conflict();
    jdbc.update(
        "UPDATE library_member SET"
            + " member_role='EDITOR',can_edit=NULL,can_review=NULL,can_publish=NULL,can_manage=NULL"
            + " WHERE library_id=? AND user_id=?",
        library,
        owner);
    jdbc.update(
        "UPDATE library_member SET"
            + " member_role='OWNER',can_download=TRUE,can_edit=NULL,can_review=NULL,can_publish=NULL,can_manage=NULL"
            + " WHERE library_id=? AND user_id=?",
        library,
        target);
    audit.record(actor, "LIBRARY_OWNER_TRANSFERRED", "LIBRARY", library + ":" + target);
  }

  public Access access(String actor, long documentId) {
    var document = content.metadata(documentId);
    requireOwner(actor, document.libraryId(), false);
    if (document.deletedAt() != null) throw ApiException.hidden();
    return new Access(
        document.restricted(),
        jdbc.query(
            "SELECT user_id FROM document_acl WHERE document_id=? ORDER BY user_id",
            (row, index) -> row.getLong(1),
            documentId),
        document.version());
  }

  @Transactional
  public void access(
      String actor, long documentId, boolean restricted, List<Long> users, long version) {
    var document = content.metadata(documentId);
    content.lock(document.libraryId());
    requireOwner(actor, document.libraryId(), false);
    if (document.deletedAt() != null) throw ApiException.hidden();
    var unique = new HashSet<>(users);
    if (restricted && unique.isEmpty()) throw new ApiException(400, "请至少指定一位可访问成员");
    if (restricted)
      for (Long user : unique) {
        if (user == null
            || jdbc.queryForObject(
                    "SELECT COUNT(*) FROM library_member m JOIN app_user u ON u.id=m.user_id WHERE"
                        + " m.library_id=? AND u.id=? AND u.enabled=TRUE",
                    Long.class,
                    document.libraryId(),
                    user)
                != 1) {
          throw new ApiException(400, "可访问对象须为本库已启用成员");
        }
      }
    if (jdbc.update(
            "UPDATE knowledge_document SET restricted=?,version=version+1 WHERE id=? AND version=?"
                + " AND deleted_at IS NULL",
            restricted,
            documentId,
            version)
        != 1) throw ApiException.conflict();
    jdbc.update("DELETE FROM document_acl WHERE document_id=?", documentId);
    if (restricted)
      for (long user : unique)
        jdbc.update("INSERT INTO document_acl(document_id,user_id) VALUES (?,?)", documentId, user);
    audit.record(actor, "DOCUMENT_ACCESS_CHANGED", "DOCUMENT", documentId);
  }

  @Transactional
  public void deleteDocument(String actor, long documentId, long version) {
    var document = content.metadata(documentId);
    content.lock(document.libraryId());
    content.requireWritable(document.libraryId());
    long user = accounts.require(actor).id();
    String role = content.role(document.libraryId(), user);
    content.requireReadable(documentId, user);
    boolean ownDraft =
        document.authorId() == user
            && document.status().equals("DRAFT")
            && content.has(document.libraryId(), user, "EDIT");
    if (!content.canManage(document.libraryId(), user) && !ownDraft) throw ApiException.forbidden();
    if (jdbc.update(
            "UPDATE knowledge_document SET deleted_at=CURRENT_TIMESTAMP(6),version=version+1 WHERE"
                + " id=? AND version=? AND deleted_at IS NULL",
            documentId,
            version)
        != 1) throw ApiException.conflict();
    cancelTasks(document.libraryId(), documentId);
    searchIndex.rebuild(documentId);
    audit.record(actor, "DOCUMENT_RECYCLED", "DOCUMENT", documentId);
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public List<RecycledDocument> recycledDocuments(String actor, long library) {
    content.lock(library);
    long user = requireOwner(actor, library, false);
    var cutoff = restoreCutoff().toInstant();
    boolean active =
        "ACTIVE"
            .equals(
                jdbc.queryForObject(
                    "SELECT state FROM knowledge_library WHERE id=?", String.class, library));
    return jdbc.query(
        """
        SELECT d.id,d.title,d.status,d.version,d.deleted_at FROM knowledge_document d
        JOIN library_member m ON m.library_id=d.library_id AND m.user_id=?
        WHERE d.library_id=? AND d.deleted_at IS NOT NULL AND NOT EXISTS(SELECT 1 FROM document_purge p WHERE p.document_id=d.id) AND
        """
            + ContentRepository.ACL
            + " ORDER BY d.deleted_at DESC LIMIT 100",
        (row, index) ->
            new RecycledDocument(
                row.getLong(1),
                row.getString(2),
                row.getString(3),
                row.getLong(4),
                row.getTimestamp(5).toInstant(),
                row.getTimestamp(5).toInstant().plus(retentionDays, ChronoUnit.DAYS),
                active && !row.getTimestamp(5).toInstant().isBefore(cutoff)),
        user,
        library);
  }

  @Transactional
  public void restoreDocument(String actor, long documentId, long version) {
    var document = content.metadata(documentId);
    content.lock(document.libraryId());
    long user = requireOwner(actor, document.libraryId(), false);
    content.requireGovernanceRead(documentId, user);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_purge WHERE document_id=?", Integer.class, documentId)
        > 0) throw new ApiException(410, "资料已永久删除，不能恢复");
    content.requireWritable(document.libraryId());
    if (jdbc.update(
            "UPDATE knowledge_document SET deleted_at=NULL,version=version+1 WHERE id=? AND"
                + " version=? AND deleted_at>=?",
            documentId,
            version,
            restoreCutoff())
        != 1) {
      throw new ApiException(409, "资料状态或版本已变化，也可能已超过可恢复期限");
    }
    searchIndex.rebuild(documentId);
    audit.record(actor, "DOCUMENT_RESTORED", "DOCUMENT", documentId);
  }

  @Transactional(
      isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED,
      rollbackFor = java.io.IOException.class)
  public void download(
      String actor, long documentId, cn.zhixu.knowledge.storage.DownloadTarget target)
      throws java.io.IOException {
    long user = requireDownloadAccount(actor);
    content.requireReadable(documentId, user);
    var document = content.metadata(documentId);
    content.lock(document.libraryId());
    content.requireReadable(documentId, user);
    document = content.metadata(documentId);
    if (!content.canDownload(document.libraryId(), user)) throw ApiException.forbidden();
    masking.requireOriginal(actor);
    try (var body = verifiedOriginal(document)) {
      requireDownloadAccount(actor);
      content.requireReadable(documentId, user);
      body.writeTo(document.filename(), target);
      audit.record(actor, "DOCUMENT_DOWNLOADED", "DOCUMENT", documentId);
    }
  }

  @Transactional(
      isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED,
      rollbackFor = IOException.class)
  public ParserClient.Preview preview(String actor, long documentId, long revision, int page)
      throws IOException {
    long user = requireDownloadAccount(actor);
    content.requireReadable(documentId, user);
    content.lock(content.metadata(documentId).libraryId());
    content.requireReadable(documentId, user);
    var document = content.metadata(documentId);
    if (document.contentRevision() != revision) throw new ApiException(409, "文件版本已更新，请重新打开资料");
    if (page < 1 || page > 2000) throw new ApiException(400, "预览页不存在");
    masking.requireOriginal(actor);
    String format = previewFormat(document.mediaType());
    try (var body = verifiedOriginal(document)) {
      var preview = parser.preview(body.input(), format, page);
      requireDownloadAccount(actor);
      content.requireReadable(documentId, user);
      DownloadBudget.beforeResponse();
      audit.record(actor, "DOCUMENT_PREVIEWED", "DOCUMENT", documentId);
      return preview;
    }
  }

  static String previewFormat(String mediaType) {
    return switch (mediaType == null ? "" : mediaType) {
      case "application/pdf" -> "pdf";
      case "image/png" -> "png";
      case "image/jpeg" -> "jpg";
      case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx";
      case "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx";
      case "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx";
      default -> throw new ApiException(415, "此原件格式没有独立预览页");
    };
  }

  private DownloadBody verifiedOriginal(ContentRepository.Document document) throws IOException {
    if (document.objectKey() != null)
      return storage.openVerified(document.objectKey(), document.byteSize(), document.sha256());
    return DownloadBody.inline(
        jdbc.queryForObject(
            "SELECT original_data FROM knowledge_document WHERE id=?", byte[].class, document.id()),
        document.byteSize(),
        document.sha256());
  }

  private long requireDownloadAccount(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw new ApiException(403, "请先修改管理员重置的密码");
    return account.id();
  }

  private Timestamp restoreCutoff() {
    return Timestamp.from(Instant.now().minus(retentionDays, ChronoUnit.DAYS));
  }

  private void cancelTasks(long library, Long document) {
    String condition = document == null ? "library_id=?" : "id=?";
    long target = document == null ? library : document;
    jdbc.update(
        "UPDATE document_task SET"
            + " state='CANCELLED',lease_token=NULL,lease_until=NULL,version=version+1,error_code='RECYCLED',error_message='资料已移入回收站',updated_at=CURRENT_TIMESTAMP(6)"
            + " WHERE state IN ('QUEUED','RUNNING','RETRY_WAIT') AND document_id IN (SELECT id FROM"
            + " knowledge_document WHERE "
            + condition
            + ")",
        target);
    jdbc.update(
        "UPDATE knowledge_document SET parse_state='CANCELLED' WHERE parse_state IN"
            + " ('QUEUED','RUNNING','RETRY_WAIT') AND "
            + condition,
        target);
    jdbc.update(
        "UPDATE document_revision SET parse_state='CANCELLED',version=version+1 WHERE state='DRAFT'"
            + " AND parse_state IN ('QUEUED','RUNNING','RETRY_WAIT') AND document_id IN (SELECT id"
            + " FROM knowledge_document WHERE "
            + condition
            + ")",
        target);
  }
}
