package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class DocumentPurgeService {
  public record Version(long number, String state, String parseState, long byteSize) {}

  public record Plan(
      long documentVersion,
      long holdVersion,
      String fingerprint,
      String title,
      Instant earliestDeletionAt,
      Instant serverTime,
      boolean eligible,
      List<String> blockers,
      long logicalBytes,
      List<Version> versions,
      int objects) {}

  public record Commit(
      long documentVersion,
      long holdVersion,
      String fingerprint,
      String requestId,
      String confirmation,
      String reason) {}

  public record Receipt(
      long documentId,
      long libraryId,
      String actorName,
      String reason,
      Instant erasedAt,
      long logicalBytes,
      int versions,
      int objects,
      int completedObjects,
      int pendingObjects,
      String lastCode) {}

  public record Page(List<Receipt> items, Long nextBefore) {}

  record ObjectRef(String key, String hash, long size) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final RetentionHoldService holds;
  private final RecycleReviewService reviews;
  private final AuditService audit;
  private final Clock clock;
  private final ObjectMapper mapper;

  public DocumentPurgeService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      RetentionHoldService holds,
      RecycleReviewService reviews,
      AuditService audit,
      Clock clock,
      ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.holds = holds;
    this.reviews = reviews;
    this.audit = audit;
    this.clock = clock;
    this.mapper = mapper;
  }

  private AccountService.Account authorize(String actor, long document) {
    content.lock(content.metadata(document).libraryId());
    var account = accounts.require(actor);
    content.requireGovernanceRead(document, account.id());
    return account;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Plan preview(String actor, long document) {
    authorize(actor, document);
    if (exists(document)) throw new ApiException(410, "资料已永久删除，请查看销毁记录");
    var review = reviews.review(actor, document);
    var current = content.metadata(document);
    var earliest = current.deletedAt().plus(Duration.ofDays(30));
    var now = Instant.now(clock);
    var blockers = new ArrayList<String>();
    if (!"ACTIVE".equals(review.libraryState())) blockers.add("知识库当前只读");
    if (now.isBefore(earliest)) blockers.add("进入回收站尚未满30天");
    if (review.hold().active()) blockers.add("资料处于保留冻结：" + review.hold().reason());
    var versions =
        jdbc.query(
            "SELECT revision_number,state,parse_state,byte_size FROM document_revision WHERE"
                + " document_id=? AND purged_at IS NULL ORDER BY revision_number",
            (r, i) -> new Version(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4)),
            document);
    var snapshot =
        jdbc.queryForList(
            "SELECT revision_number,version,sha256,object_key,purged_at FROM document_revision"
                + " WHERE document_id=? ORDER BY revision_number",
            document);
    String hash =
        hash(
            List.of(
                document,
                current.version(),
                current.deletedAt().toString(),
                current.sha256(),
                Objects.toString(current.objectKey(), ""),
                review.hold().version(),
                snapshot,
                objects(document)));
    return new Plan(
        current.version(),
        review.hold().version(),
        hash,
        current.title(),
        earliest,
        now,
        blockers.isEmpty(),
        List.copyOf(blockers),
        review.logicalBytes(),
        versions,
        objects(document).size());
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Receipt purge(String actor, long document, Commit input) {
    validate(input);
    // Same ordering as revision cleanup/backup: global storage guard, then library, then hold.
    jdbc.queryForObject(
        "SELECT id FROM storage_snapshot_guard WHERE id=1 FOR UPDATE", Integer.class);
    var account = authorize(actor, document);
    String requestHash = hash(input);
    if (exists(document)) {
      var row =
          jdbc.queryForMap(
              "SELECT request_id,request_hash FROM document_purge WHERE document_id=?", document);
      if (input.requestId().equals(row.get("request_id"))
          && requestHash.equals(row.get("request_hash"))) return receipt(actor, document);
      throw new ApiException(410, "资料已永久删除，请查看销毁记录");
    }
    content.requireWritable(content.metadata(document).libraryId());
    holds.requirePurgeAllowed(actor, document);
    var plan = preview(actor, document);
    if (!plan.eligible()) throw new ApiException(409, String.join("；", plan.blockers()));
    if (plan.documentVersion() != input.documentVersion()
        || plan.holdVersion() != input.holdVersion()
        || !plan.fingerprint().equals(input.fingerprint()))
      throw new ApiException(409, "保留范围已变化，请重新预演后确认");
    if (!plan.title().equals(input.confirmation()))
      throw new ApiException(400, "资料名称不一致，请完整输入当前资料名称");
    long library = content.metadata(document).libraryId();
    var now = Instant.now(clock);
    var objects = objects(document);
    jdbc.update(
        "INSERT INTO"
            + " document_purge(document_id,library_id,request_id,request_hash,source_version,actor,actor_name,reason,erased_at,logical_bytes,versions_erased)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?)",
        document,
        library,
        input.requestId(),
        requestHash,
        plan.documentVersion(),
        actor,
        account.displayName(),
        input.reason().strip(),
        Timestamp.from(now),
        plan.logicalBytes(),
        plan.versions().size());
    jdbc.update(
        "INSERT INTO purge_ledger_outbox(document_id,request_hash) VALUES (?,?)",
        document,
        requestHash);
    for (var object : objects)
      jdbc.update(
          "INSERT INTO"
              + " purge_object_cleanup(document_id,object_key,sha256,byte_size,next_attempt_at)"
              + " VALUES (?,?,?,?,?)",
          document,
          object.key(),
          object.hash(),
          object.size(),
          Timestamp.from(now));
    jdbc.update(
        "DELETE FROM upload_chunk WHERE session_id IN (SELECT id FROM upload_session WHERE"
            + " document_id=?)",
        document);
    jdbc.update(
        "UPDATE upload_session SET filename='已永久删除',sha256=?,state='CANCELLED' WHERE document_id=?",
        hash(List.of("purged", document)),
        document);
    for (String table :
        List.of(
            "document_search_chunk",
            "document_embedding_chunk",
            "embedding_target_chunk",
            "embedding_target_job",
            "embedding_target_generation",
            "embedding_snapshot_chunk",
            "embedding_index_snapshot",
            "embedding_index_publication",
            "embedding_job",
            "document_text_chunk",
            "revision_text_chunk",
            "document_task",
            "document_comment",
            "reader_annotation",
            "document_share",
            "document_edit_lease",
            "document_tag",
            "document_metadata_history",
            "document_metadata",
            "web_capture_result",
            "document_review_reminder",
            "document_review_event",
            "document_review_assignment",
            "governance_notice_delivery",
            "personal_document_favorite"))
      jdbc.update("DELETE FROM " + table + " WHERE document_id=?", document);
    jdbc.update(
        "UPDATE document_revision SET"
            + " content='',original_data=?,object_key=NULL,locations_json=NULL,warnings_json=NULL,filename='已永久删除',change_note='',sha256=?,byte_size=0,purged_at=?,version=version+1"
            + " WHERE document_id=?",
        new byte[0],
        hash(List.of("purged", document)),
        Timestamp.from(now),
        document);
    // Keep only identity/authorization metadata and the permanent tombstone; never reuse original
    // SHA.
    jdbc.update(
        "UPDATE knowledge_document SET"
            + " title='已永久删除资料',filename='已永久删除',content='',original_data=?,object_key=NULL,locations_json=NULL,warnings_json=NULL,media_type='text/plain',parse_state='CANCELLED',sha256=?,byte_size=0,version=version+1"
            + " WHERE id=?",
        new byte[0],
        hash(List.of("purged", document)),
        document);
    if (jdbc.update(
            "UPDATE knowledge_library SET used_bytes=used_bytes-?,version=version+1 WHERE id=? AND"
                + " used_bytes>=?",
            plan.logicalBytes(),
            library,
            plan.logicalBytes())
        != 1) throw new ApiException(409, "容量统计存在差异，销毁未提交，请先核查");
    audit.record(actor, "DOCUMENT_PERMANENTLY_ERASED", "DOCUMENT", document);
    return receipt(actor, document);
  }

  List<ObjectRef> objects(long document) {
    var rows =
        jdbc.query(
            "SELECT object_key,sha256,byte_size FROM knowledge_document WHERE id=? AND object_key"
                + " IS NOT NULL UNION ALL SELECT object_key,sha256,byte_size FROM document_revision"
                + " WHERE document_id=? AND object_key IS NOT NULL UNION ALL SELECT"
                + " c.object_key,c.sha256,c.byte_size FROM upload_chunk c JOIN upload_session u ON"
                + " u.id=c.session_id WHERE u.document_id=?",
            (r, i) -> new ObjectRef(r.getString(1), r.getString(2), r.getLong(3)),
            document,
            document,
            document);
    var unique = new TreeMap<String, ObjectRef>();
    for (var row : rows) {
      if (!row.key().matches("[a-f0-9]{32}")
          || !row.hash().matches("[a-f0-9]{64}")
          || row.size() < 0) throw new ApiException(409, "原件引用异常，暂不能销毁");
      var old = unique.put(row.key(), row);
      if (old != null && !old.equals(row)) throw new ApiException(409, "原件引用摘要冲突，请先核查");
    }
    // Every task source must be covered by a current/revision reference; do not guess missing
    // hashes.
    for (String key :
        jdbc.queryForList(
            "SELECT DISTINCT source_object_key FROM document_task WHERE document_id=? AND"
                + " source_object_key IS NOT NULL",
            String.class,
            document)) if (!unique.containsKey(key)) throw new ApiException(409, "解析原件引用不完整，请先核查");
    return List.copyOf(unique.values());
  }

  boolean exists(long document) {
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_purge WHERE document_id=?", Integer.class, document)
        > 0;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Receipt receipt(String actor, long document) {
    authorize(actor, document);
    return load(document);
  }

  private Receipt load(long document) {
    var rows =
        jdbc.query(
            "SELECT p.*, (SELECT COUNT(*) FROM purge_object_cleanup o WHERE"
                + " o.document_id=p.document_id) AS objects,(SELECT COUNT(*) FROM"
                + " purge_object_cleanup o WHERE o.document_id=p.document_id AND o.state='DONE') AS"
                + " done,(SELECT MAX(last_code) FROM purge_object_cleanup o WHERE"
                + " o.document_id=p.document_id AND o.state<>'DONE') AS code FROM document_purge p"
                + " WHERE p.document_id=?",
            (r, i) ->
                new Receipt(
                    r.getLong("document_id"),
                    r.getLong("library_id"),
                    r.getString("actor_name"),
                    r.getString("reason"),
                    r.getTimestamp("erased_at").toInstant(),
                    r.getLong("logical_bytes"),
                    r.getInt("versions_erased"),
                    r.getInt("objects"),
                    r.getInt("done"),
                    r.getInt("objects") - r.getInt("done"),
                    r.getString("code")),
            document);
    if (rows.isEmpty()) throw ApiException.hidden();
    return rows.getFirst();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Page history(String actor, long library, long before) {
    var account = accounts.require(actor);
    if (!content.canManage(library, account.id())) throw ApiException.hidden();
    content.permissions(library, account.id());
    if (before < 1) throw new ApiException(400, "分页参数无效");
    var ids =
        jdbc.query(
            "SELECT d.id FROM knowledge_document d JOIN "
                + LibraryMembershipSql.FOR_USER
                + " m ON m.library_id=d.library_id JOIN document_purge p ON p.document_id=d.id"
                + " WHERE d.library_id=? AND d.id<? AND "
                + ContentRepository.ACL
                + " ORDER BY d.id DESC LIMIT 21",
            (r, i) -> r.getLong(1),
            account.id(),
            account.id(),
            library,
            before);
    var visible = ids.stream().limit(20).map(this::load).toList();
    return new Page(visible, ids.size() > 20 ? visible.getLast().documentId() : null);
  }

  private String hash(Object value) {
    try {
      return HexFormat.of()
          .formatHex(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(mapper.writeValueAsBytes(value)));
    } catch (Exception e) {
      throw new IllegalStateException("Cannot fingerprint deletion manifest", e);
    }
  }

  private static void validate(Commit in) {
    if (in == null
        || in.documentVersion() < 0
        || in.holdVersion() < 0
        || in.fingerprint() == null
        || !in.fingerprint().matches("[a-f0-9]{64}")
        || in.requestId() == null
        || !in.requestId().matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        || in.confirmation() == null
        || in.confirmation().length() > 200
        || in.reason() == null
        || in.reason().strip().isEmpty()
        || in.reason().length() > 1000)
      throw new ApiException(400, "请提供完整预演、请求标识、资料名称及1至1000字符的销毁原因");
  }
}
