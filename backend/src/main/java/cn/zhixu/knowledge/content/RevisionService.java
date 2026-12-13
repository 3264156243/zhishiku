package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.storage.LocalObjectStore;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RevisionService {
  public record Revision(
      long number,
      long creatorId,
      String creatorName,
      String filename,
      long byteSize,
      String state,
      long version,
      String changeNote,
      Instant createdAt,
      boolean current,
      String parseState,
      Long taskId,
      Long taskVersion,
      String errorMessage) {}

  public record Preview(
      long number,
      String filename,
      String content,
      String locationsJson,
      String warningsJson,
      String state) {}

  public record Snapshot(long documentVersion, List<Revision> versions) {}

  private final JdbcTemplate jdbc;
  private final cn.zhixu.knowledge.search.SearchIndexRepository searchIndex;
  private final DocumentMetadataService metadata;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final cn.zhixu.knowledge.security.SensitiveOutput masking;
  private final LocalObjectStore storage;
  private final TextPayloadRepository payloads;
  private final DocumentEditLeaseService editLeases;
  private final RetentionHoldService retentionHolds;
  private final ReviewWorkflowService reviewWorkflow;
  private final cn.zhixu.knowledge.processing.ParserClient parser;

  public RevisionService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      AuditService audit,
      cn.zhixu.knowledge.security.SensitiveOutput masking,
      LocalObjectStore storage,
      TextPayloadRepository payloads,
      cn.zhixu.knowledge.search.SearchIndexRepository searchIndex,
      DocumentMetadataService metadata,
      DocumentEditLeaseService editLeases,
      RetentionHoldService retentionHolds,
      cn.zhixu.knowledge.processing.ParserClient parser,
      ReviewWorkflowService reviewWorkflow) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
    this.masking = masking;
    this.storage = storage;
    this.payloads = payloads;
    this.searchIndex = searchIndex;
    this.metadata = metadata;
    this.editLeases = editLeases;
    this.retentionHolds = retentionHolds;
    this.parser = parser;
    this.reviewWorkflow = reviewWorkflow;
  }

  public void capturePublished(long document) {
    int created =
        jdbc.update(
            """
            INSERT INTO document_revision(document_id,revision_number,creator_id,filename,content,original_data,object_key,
                media_type,locations_json,warnings_json,sha256,byte_size,state)
            SELECT id,content_revision,author_id,filename,content,original_data,object_key,media_type,locations_json,warnings_json,sha256,byte_size,'PUBLISHED'
            FROM knowledge_document WHERE id=? AND status='PUBLISHED' AND parse_state='READY'
                AND NOT EXISTS(SELECT 1 FROM document_revision r WHERE r.document_id=knowledge_document.id AND r.revision_number=knowledge_document.content_revision)
            """,
            document);
    if (created == 1)
      payloads.capture(
          document,
          jdbc.queryForObject(
              "SELECT content_revision FROM knowledge_document WHERE id=?", Long.class, document));
  }

  private long requireRead(String actor, long document) {
    long user = accounts.require(actor).id();
    content.requireReadable(document, user);
    return user;
  }

  private ContentRepository.Document requireWrite(String actor, long document) {
    var initial = content.metadata(document);
    content.lock(initial.libraryId());
    long user = requireRead(actor, document);
    content.requireWritable(initial.libraryId());
    if (!content.has(initial.libraryId(), user, "EDIT")) throw ApiException.forbidden();
    var current = content.metadata(document);
    if (!current.status().equals("PUBLISHED") || !current.parseState().equals("READY"))
      throw new ApiException(409, "当前资料发布完成后可创建内容修订");
    return current;
  }

  @Transactional
  public List<Revision> list(String actor, long document) {
    content.lock(content.metadata(document).libraryId());
    long user = requireRead(actor, document);
    String role = content.role(content.metadata(document).libraryId(), user);
    return jdbc.query(
        """
        SELECT r.revision_number,r.creator_id,r.filename,r.byte_size,r.state,r.version,r.change_note,r.created_at,u.display_name,(r.revision_number=d.content_revision) AS is_current,
            r.parse_state,t.id AS task_id,t.version AS task_version,t.error_message
        FROM document_revision r JOIN app_user u ON u.id=r.creator_id JOIN knowledge_document d ON d.id=r.document_id
        LEFT JOIN document_task t ON t.document_id=r.document_id AND t.revision_number=r.revision_number
        WHERE r.document_id=? AND r.purged_at IS NULL AND (r.state='PUBLISHED' OR r.creator_id=? OR ?=TRUE) ORDER BY r.revision_number DESC LIMIT 100
        """,
        (row, index) ->
            new Revision(
                row.getLong("revision_number"),
                row.getLong("creator_id"),
                row.getString("display_name"),
                row.getString("filename"),
                row.getLong("byte_size"),
                row.getString("state"),
                row.getLong("version"),
                row.getString("change_note"),
                row.getTimestamp("created_at").toInstant(),
                row.getBoolean("is_current"),
                row.getString("parse_state"),
                row.getObject("task_id", Long.class),
                row.getObject("task_version", Long.class),
                row.getString("error_message")),
        document,
        user,
        content.has(content.metadata(document).libraryId(), user, "REVIEW")
            || content.canManage(content.metadata(document).libraryId(), user));
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public Snapshot snapshot(String actor, long document) {
    var versions = list(actor, document);
    return new Snapshot(content.metadata(document).version(), versions);
  }

  private void requireRevision(String actor, long document, long number) {
    content.lock(content.metadata(document).libraryId());
    long user = requireRead(actor, document);
    String role = content.role(content.metadata(document).libraryId(), user);
    var rows =
        jdbc.query(
            "SELECT state,creator_id,purged_at FROM document_revision WHERE document_id=? AND"
                + " revision_number=?",
            (row, index) -> new Object[] {row.getString(1), row.getLong(2), row.getTimestamp(3)},
            document,
            number);
    if (rows.isEmpty()) throw ApiException.hidden();
    var revision = rows.getFirst();
    if (!revision[0].equals("PUBLISHED")
        && !revision[1].equals(user)
        && !content.has(content.metadata(document).libraryId(), user, "REVIEW")
        && !content.canManage(content.metadata(document).libraryId(), user))
      throw ApiException.hidden();
    if (revision[2] != null) throw new ApiException(410, "该历史版本已按保留策略清理");
  }

  @Transactional
  public Preview preview(String actor, long document, long number) {
    requireRevision(actor, document, number);
    return jdbc.queryForObject(
        "SELECT revision_number,filename,content,locations_json,warnings_json,state FROM"
            + " document_revision WHERE document_id=? AND revision_number=?",
        (row, index) ->
            new Preview(
                row.getLong(1),
                row.getString(2),
                payloads.read(document, number, "BODY", row.getString(3)),
                payloads.read(document, number, "LOCATIONS", row.getString(4)),
                row.getString(5),
                row.getString(6)),
        document,
        number);
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public ContentRepository.Document source(String actor, long document, long number) {
    requireDownloadAccount(actor);
    requireRevision(actor, document, number);
    var current = content.metadata(document);
    return jdbc.queryForObject(
        "SELECT"
            + " filename,content,locations_json,warnings_json,state,version,byte_size,sha256,media_type,parse_state"
            + " FROM document_revision WHERE document_id=? AND revision_number=?",
        (row, index) -> {
          if (!"READY".equals(row.getString("parse_state")))
            throw new ApiException(409, "此版本尚未完成解析，请稍后重试");
          return new ContentRepository.Document(
              document,
              current.libraryId(),
              current.authorId(),
              current.title(),
              row.getString("filename"),
              payloads.read(document, number, "BODY", row.getString("content")),
              row.getString("state"),
              row.getLong("version"),
              row.getLong("byte_size"),
              row.getString("sha256"),
              current.restricted(),
              null,
              row.getString("parse_state"),
              row.getString("media_type"),
              payloads.read(document, number, "LOCATIONS", row.getString("locations_json")),
              row.getString("warnings_json"),
              null,
              number,
              current.noteSubmission());
        },
        document,
        number);
  }

  @Transactional(
      isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED,
      rollbackFor = java.io.IOException.class)
  public cn.zhixu.knowledge.processing.ParserClient.Preview sourcePreview(
      String actor, long document, long number, int page) throws java.io.IOException {
    requireDownloadAccount(actor);
    requireRevision(actor, document, number);
    masking.requireOriginal(actor);
    if (page < 1 || page > 2000) throw new ApiException(400, "预览页不存在");
    record Source(String media, String state, String key, byte[] bytes, long size, String hash) {}
    var source =
        jdbc.queryForObject(
            "SELECT media_type,parse_state,object_key,CASE WHEN object_key IS NULL THEN"
                + " original_data ELSE NULL END,byte_size,sha256 FROM document_revision WHERE"
                + " document_id=? AND revision_number=?",
            (row, index) ->
                new Source(
                    row.getString(1),
                    row.getString(2),
                    row.getString(3),
                    row.getBytes(4),
                    row.getLong(5),
                    row.getString(6)),
            document,
            number);
    if (!"READY".equals(source.state())) throw new ApiException(409, "此版本尚未完成解析，请稍后重试");
    String format = GovernanceService.previewFormat(source.media());
    try (var body =
        source.key() == null
            ? cn.zhixu.knowledge.storage.DownloadBody.inline(
                source.bytes(), source.size(), source.hash())
            : storage.openVerified(source.key(), source.size(), source.hash())) {
      var preview = parser.preview(body.input(), format, page);
      requireDownloadAccount(actor);
      requireRevision(actor, document, number);
      cn.zhixu.knowledge.storage.DownloadBudget.beforeResponse();
      audit.record(actor, "REVISION_PREVIEWED", "DOCUMENT", document);
      return preview;
    }
  }

  private long next(long document) {
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_revision WHERE document_id=? AND state IN"
                + " ('DRAFT','PENDING')",
            Long.class,
            document)
        > 0) throw new ApiException(409, "已有未完成修订，请先发布或撤销");
    long number =
        jdbc.queryForObject(
            "SELECT COALESCE(MAX(revision_number),0)+1 FROM document_revision WHERE document_id=?",
            Long.class,
            document);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_revision WHERE document_id=? AND purged_at IS NULL",
            Long.class,
            document)
        >= 100) throw new ApiException(409, "当前最多保留100个内容版本，请由负责人预览并清理历史版本");
    return number;
  }

  @Transactional(rollbackFor = java.io.IOException.class)
  public long createFile(
      String actor,
      long document,
      long currentVersion,
      org.springframework.web.multipart.MultipartFile file,
      String note)
      throws java.io.IOException {
    return createFile(actor, document, currentVersion, file, note, null);
  }

  @Transactional(rollbackFor = java.io.IOException.class)
  public long createFile(
      String actor,
      long document,
      long currentVersion,
      org.springframework.web.multipart.MultipartFile file,
      String note,
      DocumentEditLeaseService.Proof proof)
      throws java.io.IOException {
    editLeases.checkWrite(actor, document, proof);
    String name = file.getOriginalFilename();
    String lower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
    if (lower.endsWith(".txt") || lower.endsWith(".md"))
      return create(actor, document, currentVersion, name, file.getBytes(), note, proof);
    if (note == null || note.length() > 500) throw new ApiException(400, "修订说明最多500字符");
    var current = requireWrite(actor, document);
    if (current.version() != currentVersion) throw ApiException.conflict();
    capturePublished(document);
    long number = next(document);
    content.checkQuota(current.libraryId(), file.getSize());
    var object = storage.putTransactional(file.getInputStream());
    var format =
        cn.zhixu.knowledge.processing.DocumentFormat.inspect(name, storage.path(object.key()));
    content.checkQuota(current.libraryId(), object.size());
    jdbc.update(
        """
        INSERT INTO document_revision(document_id,revision_number,creator_id,filename,content,original_data,object_key,
          media_type,sha256,byte_size,state,change_note,parse_state) VALUES (?,?,?,?,?,?,?,?,?,?,'DRAFT',?,'QUEUED')
        """,
        document,
        number,
        accounts.require(actor).id(),
        name,
        "",
        new byte[0],
        object.key(),
        format.mediaType(),
        object.sha256(),
        object.size(),
        note.strip());
    jdbc.update(
        "INSERT INTO"
            + " document_task(document_id,revision_number,actor_id,format,source_object_key,source_filename)"
            + " VALUES (?,?,?,?,?,?)",
        document,
        number,
        accounts.require(actor).id(),
        format.extension(),
        object.key(),
        name);
    jdbc.update(
        "UPDATE knowledge_library SET used_bytes=used_bytes+?,version=version+1 WHERE id=?",
        object.size(),
        current.libraryId());
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    editLeases.checkWrite(actor, document, proof);
    audit.record(actor, "REVISION_PARSE_QUEUED", "DOCUMENT", document);
    return number;
  }

  @Transactional
  public long create(
      String actor,
      long document,
      long currentVersion,
      String filename,
      byte[] bytes,
      String note) {
    return create(actor, document, currentVersion, filename, bytes, note, null);
  }

  @Transactional
  public long create(
      String actor,
      long document,
      long currentVersion,
      String filename,
      byte[] bytes,
      String note,
      DocumentEditLeaseService.Proof proof) {
    if (note == null || note.length() > 500) throw new ApiException(400, "修订说明最多500字符");
    var current = requireWrite(actor, document);
    editLeases.checkWrite(actor, document, proof);
    if (current.version() != currentVersion) throw ApiException.conflict();
    var text = TextDocument.inspect(filename, bytes);
    capturePublished(document);
    long number = next(document);
    content.checkQuota(current.libraryId(), bytes.length);
    var source = text.store(bytes, storage);
    jdbc.update(
        """
        INSERT INTO document_revision(document_id,revision_number,creator_id,filename,content,original_data,object_key,media_type,sha256,byte_size,state,change_note)
        VALUES (?,?,?,?,?,?,?,'text/plain',?,?,'DRAFT',?)
        """,
        document,
        number,
        accounts.require(actor).id(),
        filename,
        "",
        source.inlineBytes(),
        source.objectKey(),
        text.sha256(),
        bytes.length,
        note.strip());
    jdbc.update(
        "UPDATE document_revision SET content=? WHERE document_id=? AND revision_number=?",
        payloads.save(document, number, "BODY", text.text()),
        document,
        number);
    jdbc.update(
        "UPDATE knowledge_library SET used_bytes=used_bytes+?,version=version+1 WHERE id=?",
        bytes.length,
        current.libraryId());
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    editLeases.checkWrite(actor, document, proof);
    audit.record(actor, "REVISION_CREATED", "DOCUMENT", document);
    return number;
  }

  @Transactional
  public long restore(String actor, long document, long number, long currentVersion) {
    return restore(actor, document, number, currentVersion, null);
  }

  @Transactional
  public long restore(
      String actor,
      long document,
      long number,
      long currentVersion,
      DocumentEditLeaseService.Proof proof) {
    var current = requireWrite(actor, document);
    editLeases.checkWrite(actor, document, proof);
    if (current.version() != currentVersion) throw ApiException.conflict();
    requireRevision(actor, document, number);
    if (!"PUBLISHED"
        .equals(
            jdbc.queryForObject(
                "SELECT state FROM document_revision WHERE document_id=? AND revision_number=?",
                String.class,
                document,
                number))) throw new ApiException(409, "请选择已发布的历史版本");
    long next = next(document);
    long bytes =
        jdbc.queryForObject(
            "SELECT byte_size FROM document_revision WHERE document_id=? AND revision_number=?",
            Long.class,
            document,
            number);
    content.checkQuota(current.libraryId(), bytes);
    jdbc.update(
        "UPDATE knowledge_library SET used_bytes=used_bytes+?,version=version+1 WHERE id=?",
        bytes,
        current.libraryId());
    jdbc.update(
        """
        INSERT INTO document_revision(document_id,revision_number,creator_id,filename,content,original_data,object_key,media_type,
            locations_json,warnings_json,sha256,byte_size,state,change_note)
        SELECT document_id,?,?,filename,content,original_data,object_key,media_type,locations_json,warnings_json,sha256,byte_size,'DRAFT',?
        FROM document_revision WHERE document_id=? AND revision_number=?
        """,
        next,
        accounts.require(actor).id(),
        "从内容版本V" + number + "恢复",
        document,
        number);
    payloads.copy(document, number, next);
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    editLeases.checkWrite(actor, document, proof);
    audit.record(actor, "REVISION_RESTORE_DRAFT_CREATED", "DOCUMENT", document);
    return next;
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void transition(String actor, long document, long number, long version, String action) {
    transition(actor, document, number, version, action, null);
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void transition(
      String actor, long document, long number, long version, String action, String reason) {
    transition(actor, document, number, version, action, reason, null);
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void transition(
      String actor,
      long document,
      long number,
      long version,
      String action,
      String reason,
      Long reviewerId) {
    reason = ReviewQueue.rejectionReason(action, reason);
    if (reviewerId != null && !"submit".equals(action))
      throw new ApiException(400, "只能在提交审核时指定审核人");
    content.lock(content.metadata(document).libraryId());
    long reader = requireRead(actor, document);
    var current = content.metadata(document);
    content.requireWritable(current.libraryId());
    if (!current.status().equals("PUBLISHED") || !current.parseState().equals("READY"))
      throw ApiException.conflict();
    requireRevision(actor, document, number);
    long user = accounts.require(actor).id();
    String role = content.role(current.libraryId(), user);
    long creator =
        jdbc.queryForObject(
            "SELECT creator_id FROM document_revision WHERE document_id=? AND revision_number=?",
            Long.class,
            document,
            number);
    String before;
    String after;
    switch (action) {
      case "submit" -> {
        if (creator != user || !content.has(current.libraryId(), user, "EDIT"))
          throw ApiException.forbidden();
        content.requireReviewableLibrary(current.libraryId());
        before = "DRAFT";
        after = "PENDING";
      }
      case "publish" -> {
        if (creator != user || !content.directPublish(current, user))
          throw ApiException.forbidden();
        before = "DRAFT";
        after = "PUBLISHED";
      }
      case "approve", "reject" -> {
        if (creator == user || !content.has(content.metadata(document).libraryId(), user, "REVIEW"))
          throw ApiException.forbidden();
        reviewWorkflow.requireDecision(actor, document, number);
        before = "PENDING";
        after = action.equals("approve") ? "PUBLISHED" : "DRAFT";
      }
      case "cancel" -> {
        if ((!content.has(current.libraryId(), user, "EDIT") || creator != user)
            && !content.canManage(current.libraryId(), user)) throw ApiException.forbidden();
        before =
            jdbc.queryForObject(
                "SELECT state FROM document_revision WHERE document_id=? AND revision_number=?",
                String.class,
                document,
                number);
        if (!List.of("DRAFT", "PENDING").contains(before)) throw ApiException.conflict();
        after = "CANCELLED";
      }
      default -> throw new ApiException(400, "不支持的修订操作");
    }
    if (List.of("submit", "approve", "publish").contains(action)
        && !"READY"
            .equals(
                jdbc.queryForObject(
                    "SELECT parse_state FROM document_revision WHERE document_id=? AND"
                        + " revision_number=?",
                    String.class,
                    document,
                    number))) throw new ApiException(409, "修订解析完成后才能提交或批准");
    if (jdbc.update(
            "UPDATE document_revision SET state=?,review_reason=?,version=version+1 WHERE"
                + " document_id=? AND revision_number=? AND version=? AND state=?",
            after,
            reason,
            document,
            number,
            version,
            before)
        != 1) throw ApiException.conflict();
    if ("submit".equals(action)) reviewWorkflow.submitted(actor, document, number, reviewerId);
    else reviewWorkflow.completed(actor, document, number, action, reason, version + 1);
    if (action.equals("cancel")) {
      jdbc.update(
          "UPDATE document_task SET"
              + " state='CANCELLED',lease_token=NULL,lease_until=NULL,version=version+1,error_code='REVISION_CANCELLED',error_message='修订已撤销',updated_at=CURRENT_TIMESTAMP(6)"
              + " WHERE document_id=? AND revision_number=? AND state IN"
              + " ('QUEUED','RUNNING','RETRY_WAIT')",
          document,
          number);
      jdbc.update(
          "UPDATE document_revision SET parse_state='CANCELLED' WHERE document_id=? AND"
              + " revision_number=? AND parse_state<>'READY'",
          document,
          number);
    }
    if (List.of("approve", "publish").contains(action)) {
      String sha =
          jdbc.queryForObject(
              "SELECT sha256 FROM document_revision WHERE document_id=? AND revision_number=?",
              String.class,
              document,
              number);
      if (jdbc.queryForObject(
              "SELECT COUNT(*) FROM knowledge_document WHERE library_id=? AND id<>? AND sha256=?",
              Long.class,
              current.libraryId(),
              document,
              sha)
          > 0) throw new ApiException(409, "同库存在相同内容的资料，请核对后处理");
      jdbc.update(
          """
          UPDATE knowledge_document SET author_id=?,filename=(SELECT filename FROM document_revision WHERE document_id=? AND revision_number=?),
              content=(SELECT content FROM document_revision WHERE document_id=? AND revision_number=?),
              original_data=(SELECT original_data FROM document_revision WHERE document_id=? AND revision_number=?),
              object_key=(SELECT object_key FROM document_revision WHERE document_id=? AND revision_number=?),
              media_type=(SELECT media_type FROM document_revision WHERE document_id=? AND revision_number=?),
              locations_json=(SELECT locations_json FROM document_revision WHERE document_id=? AND revision_number=?),
              warnings_json=(SELECT warnings_json FROM document_revision WHERE document_id=? AND revision_number=?),
              sha256=?,byte_size=(SELECT byte_size FROM document_revision WHERE document_id=? AND revision_number=?),
              content_revision=?,version=version+1 WHERE id=?
          """,
          creator,
          document,
          number,
          document,
          number,
          document,
          number,
          document,
          number,
          document,
          number,
          document,
          number,
          document,
          number,
          sha,
          document,
          number,
          number,
          document);
      payloads.publish(document, number);
      searchIndex.rebuild(document);
      metadata.touch(document);
    } else jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    audit.record(
        actor, "REVISION_" + action.toUpperCase(java.util.Locale.ROOT), "DOCUMENT", document);
  }

  public record RetentionItem(
      long number, long version, String filename, String state, long byteSize) {}

  public record RetentionPlan(
      long documentVersion,
      int keepCount,
      long releasedBytes,
      List<RetentionItem> candidates,
      RetentionHoldService.State hold) {}

  @Transactional
  public void editNote(String actor, long document, long number, long version, String note) {
    editNote(actor, document, number, version, note, null);
  }

  @Transactional
  public void editNote(
      String actor,
      long document,
      long number,
      long version,
      String note,
      DocumentEditLeaseService.Proof proof) {
    if (note == null || note.length() > 500) throw new ApiException(400, "修订说明最多500字符");
    var current = requireWrite(actor, document);
    editLeases.checkWrite(actor, document, proof);
    requireRevision(actor, document, number);
    long user = accounts.require(actor).id();
    if (jdbc.queryForObject(
            "SELECT creator_id FROM document_revision WHERE document_id=? AND revision_number=?",
            Long.class,
            document,
            number)
        != user) throw ApiException.forbidden();
    if (jdbc.update(
            "UPDATE document_revision SET change_note=?,version=version+1 WHERE document_id=? AND"
                + " revision_number=? AND state='DRAFT' AND version=? AND purged_at IS NULL",
            note.strip(),
            document,
            number,
            version)
        != 1) throw new ApiException(409, "修订已送审或版本已变化，请刷新后重试");
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    editLeases.checkWrite(actor, document, proof);
    audit.record(actor, "REVISION_NOTE_UPDATED_V" + number, "DOCUMENT", document);
  }

  private ContentRepository.Document requireRetentionOwner(String actor, long document) {
    content.lock(content.metadata(document).libraryId());
    requireRead(actor, document);
    var current = content.metadata(document);
    content.requireWritable(current.libraryId());
    if (!"PUBLISHED".equals(current.status()) || !"READY".equals(current.parseState()))
      throw ApiException.conflict();
    if (!content.canManage(current.libraryId(), accounts.require(actor).id()))
      throw ApiException.forbidden();
    return current;
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public RetentionPlan retention(String actor, long document, Integer keepCount) {
    var current = requireRetentionOwner(actor, document);
    int keep =
        keepCount == null
            ? jdbc.queryForObject(
                "SELECT revision_keep_count FROM knowledge_document WHERE id=?",
                Integer.class,
                document)
            : keepCount;
    if (keep < 1 || keep > 100) throw new ApiException(400, "保留数量需在1至100之间");
    var finished =
        jdbc.query(
            "SELECT revision_number,version,filename,state,byte_size FROM document_revision WHERE"
                + " document_id=? AND purged_at IS NULL AND state IN ('PUBLISHED','CANCELLED')"
                + " ORDER BY revision_number DESC",
            (row, index) ->
                new RetentionItem(
                    row.getLong(1),
                    row.getLong(2),
                    row.getString(3),
                    row.getString(4),
                    row.getLong(5)),
            document);
    var candidates =
        finished.stream()
            .skip(keep)
            .filter(item -> item.number() != current.contentRevision())
            .toList();
    return new RetentionPlan(
        current.version(),
        keep,
        candidates.stream().mapToLong(RetentionItem::byteSize).sum(),
        candidates,
        retentionHolds.load(document, false));
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void cleanup(
      String actor,
      long document,
      long documentVersion,
      int keepCount,
      List<RetentionItem> expected) {
    // Backup holds this same guard while dumping SQL and copying durable objects.
    jdbc.queryForObject(
        "SELECT id FROM storage_snapshot_guard WHERE id=1 FOR UPDATE", Integer.class);
    var plan = retention(actor, document, keepCount);
    retentionHolds.requireCleanupAllowed(actor, document);
    if (plan.documentVersion() != documentVersion || !plan.candidates().equals(expected))
      throw ApiException.conflict();
    var current = content.metadata(document);
    for (var item : plan.candidates()) {
      jdbc.update(
          "DELETE FROM revision_text_chunk WHERE document_id=? AND revision_number=?",
          document,
          item.number());
      jdbc.update(
          "UPDATE document_revision SET"
              + " content='',original_data=?,object_key=NULL,locations_json=NULL,warnings_json=NULL,purged_at=CURRENT_TIMESTAMP(6),version=version+1"
              + " WHERE document_id=? AND revision_number=? AND purged_at IS NULL",
          new byte[0],
          document,
          item.number());
      jdbc.update(
          "UPDATE document_task SET source_object_key=NULL,version=version+1 WHERE document_id=?"
              + " AND (revision_number=? OR (revision_number=0 AND ?=1))",
          document,
          item.number(),
          item.number());
      audit.record(actor, "REVISION_PURGED_V" + item.number(), "DOCUMENT", document);
    }
    if (jdbc.update(
            "UPDATE knowledge_library SET used_bytes=used_bytes-?,version=version+1 WHERE id=? AND"
                + " used_bytes>=?",
            plan.releasedBytes(),
            current.libraryId(),
            plan.releasedBytes())
        != 1) throw new ApiException(409, "容量统计存在差异，请先进行数据核查");
    jdbc.update(
        "UPDATE knowledge_document SET revision_keep_count=?,version=version+1 WHERE id=?",
        keepCount,
        document);
    audit.record(actor, "REVISION_RETENTION_APPLIED", "DOCUMENT", document);
  }

  @Transactional(
      isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED,
      rollbackFor = java.io.IOException.class)
  public void download(
      String actor, long document, long number, cn.zhixu.knowledge.storage.DownloadTarget target)
      throws java.io.IOException {
    requireDownloadAccount(actor);
    var initial = content.metadata(document);
    content.lock(initial.libraryId());
    requireRevision(actor, document, number);
    if (!content.canDownload(initial.libraryId(), accounts.require(actor).id()))
      throw ApiException.forbidden();
    masking.requireOriginal(actor);
    record Source(String filename, String key, byte[] bytes, long size, String hash) {}
    var source =
        jdbc.queryForObject(
            "SELECT filename,object_key,CASE WHEN object_key IS NULL THEN original_data ELSE NULL"
                + " END AS inline_data,byte_size,sha256 FROM document_revision WHERE document_id=?"
                + " AND revision_number=?",
            (row, index) ->
                new Source(
                    row.getString(1),
                    row.getString(2),
                    row.getBytes(3),
                    row.getLong(4),
                    row.getString(5)),
            document,
            number);
    try (var body =
        source.key() == null
            ? cn.zhixu.knowledge.storage.DownloadBody.inline(
                source.bytes(), source.size(), source.hash())
            : storage.openVerified(source.key(), source.size(), source.hash())) {
      requireDownloadAccount(actor);
      body.writeTo(source.filename(), target);
      audit.record(actor, "REVISION_DOWNLOADED", "DOCUMENT", document);
    }
  }

  private long requireDownloadAccount(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw new ApiException(403, "请先修改管理员重置的密码");
    return account.id();
  }
}
