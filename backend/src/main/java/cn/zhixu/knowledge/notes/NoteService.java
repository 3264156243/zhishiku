package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.DocumentValiditySql;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.storage.DownloadBudget;
import cn.zhixu.knowledge.storage.DownloadTarget;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class NoteService {
  public static final int MAX_CONTENT_LENGTH = 100_000;

  public record Note(
      long id,
      String title,
      String content,
      long version,
      boolean restricted,
      String origin,
      Instant updatedAt,
      boolean writingBound) {
    public Note(
        long id,
        String title,
        String content,
        long version,
        boolean restricted,
        String origin,
        Instant updatedAt) {
      this(id, title, content, version, restricted, origin, updatedAt, false);
    }

    public Note(long id, String title, String content, long version, Instant updatedAt) {
      this(id, title, content, version, false, "MANUAL", updatedAt);
    }
  }

  public record Revision(long version, String title, Instant createdAt) {}

  private record RestoreRequest(long currentVersion, long targetVersion, long resultVersion) {}

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final AuditService audit;
  private final cn.zhixu.knowledge.security.SensitiveOutput masking;
  private final ContentRepository ids;
  private final NoteOriginService origins;
  private final NoteOrganizationService organization;
  private final NoteAttachmentService attachments;
  private final NoteWritingProvenance writing;

  public NoteService(
      JdbcTemplate jdbc,
      AccountService accounts,
      AuditService audit,
      cn.zhixu.knowledge.security.SensitiveOutput masking,
      ContentRepository ids,
      NoteOriginService origins,
      NoteOrganizationService organization,
      NoteAttachmentService attachments,
      NoteWritingProvenance writing) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.audit = audit;
    this.masking = masking;
    this.ids = ids;
    this.origins = origins;
    this.organization = organization;
    this.attachments = attachments;
    this.writing = writing;
  }

  public List<Note> list(String actor) {
    return search(actor, "", null, null);
  }

  public List<Note> search(String actor, String input) {
    return search(actor, input, null, null);
  }

  public List<Note> search(String actor, String input, Long folder, Long tag) {
    long uid = origins.user(actor);
    String q = input == null ? "" : input.strip();
    if (q.codePointCount(0, q.length()) > 256) throw new ApiException(400, "笔记搜索词最多256个字符");
    organization.validateFilters(actor, folder, tag);
    var provenance = origins.access(actor, null);
    var blocked =
        provenance.values().stream()
            .filter(NoteOriginService.Origin::restricted)
            .map(NoteOriginService.Origin::noteId)
            .toList();
    List<Object> args = new ArrayList<>();
    args.add(uid);
    args.add(uid);
    String sql =
        DocumentValiditySql.forWritingNotes()
            + "SELECT n.id,n.title,n.content,n.version,n.updated_at,"
            + NoteWritingProvenance.boundSql("n")
            + ","
            + NoteWritingProvenance.blockedSql("n")
            + " FROM personal_note n WHERE"
            + " n.owner_id=?";
    sql += " AND (NOT EXISTS(SELECT 1 FROM personal_note_origin o WHERE o.note_id=n.id)";
    if (!provenance.isEmpty()) {
      sql += " OR n.id IN (" + String.join(",", Collections.nCopies(provenance.size(), "?")) + ")";
      args.addAll(provenance.keySet());
    }
    sql += ")";
    if (!q.isEmpty() && !blocked.isEmpty()) {
      sql +=
          " AND n.id NOT IN (" + String.join(",", Collections.nCopies(blocked.size(), "?")) + ")";
      args.addAll(blocked);
    }
    if (!q.isEmpty()) {
      sql +=
          " AND NOT "
              + NoteWritingProvenance.blockedSql("n")
              + " AND (LOCATE(?,n.title)>0 OR LOCATE(?,n.content)>0)";
      args.add(q);
      args.add(q);
    }
    if (folder != null) {
      if (folder == 0)
        sql += " AND NOT EXISTS (SELECT 1 FROM personal_note_folder f WHERE f.note_id=n.id)";
      else {
        sql +=
            " AND EXISTS (SELECT 1 FROM personal_note_folder f WHERE f.note_id=n.id AND"
                + " f.folder_id=?)";
        args.add(folder);
      }
    }
    if (tag != null) {
      sql += " AND EXISTS (SELECT 1 FROM personal_note_tag t WHERE t.note_id=n.id AND t.tag_id=?)";
      args.add(tag);
    }
    sql += " ORDER BY n.updated_at DESC,n.id DESC LIMIT 100";
    var result =
        jdbc.query(
            sql,
            (r, n) -> visible(readWritingState(r, n), provenance.get(r.getLong(1))),
            args.toArray());
    origins.user(actor);
    return result;
  }

  private Note visible(Note n, NoteOriginService.Origin o) {
    if (o == null) return n;
    return o.restricted()
        ? new Note(n.id(), "来源受限笔记", "", n.version(), true, "CONVERSATION", null, n.writingBound())
        : withOrigin(n, true);
  }

  private static Note withOrigin(Note note, boolean derived) {
    return derived
        ? new Note(
            note.id(),
            note.title(),
            note.content(),
            note.version(),
            note.restricted(),
            "CONVERSATION",
            note.updatedAt(),
            note.writingBound())
        : note;
  }

  private static Note readNote(java.sql.ResultSet row, int index) throws java.sql.SQLException {
    return new Note(
        row.getLong(1),
        row.getString(2),
        row.getString(3),
        row.getLong(4),
        row.getTimestamp(5).toInstant());
  }

  private static Note readWritingState(java.sql.ResultSet row, int index)
      throws java.sql.SQLException {
    if (row.getBoolean(7))
      return new Note(row.getLong(1), "来源受限笔记", "", row.getLong(4), true, "MANUAL", null, true);
    if (!row.getBoolean(6)) return readNote(row, index);
    return new Note(
        row.getLong(1),
        row.getString(2),
        row.getString(3),
        row.getLong(4),
        false,
        "MANUAL",
        row.getTimestamp(5).toInstant(),
        true);
  }

  public Note get(String actor, long id) {
    long uid = origins.user(actor);
    var origin = origins.access(actor, id).get(id);
    var rows =
        jdbc.query(
            DocumentValiditySql.forWritingNotes()
                + "SELECT n.id,n.title,n.content,n.version,n.updated_at,"
                + NoteWritingProvenance.boundSql("n")
                + ","
                + NoteWritingProvenance.blockedSql("n")
                + " FROM personal_note n WHERE n.id=? AND n.owner_id=?"
                + (origin == null
                    ? " AND NOT EXISTS(SELECT 1 FROM personal_note_origin o WHERE"
                        + " o.note_id=n.id)"
                    : ""),
            NoteService::readWritingState,
            uid,
            id,
            uid);
    if (rows.isEmpty()) throw ApiException.hidden();
    origins.user(actor);
    return visible(rows.getFirst(), origin);
  }

  Note lockForWriting(String actor, long id) {
    return lockForWriting(actor, id, List.of());
  }

  Note lockForWriting(String actor, long id, List<NoteWritingProvenance.Source> sources) {
    requireOwned(actor, id, sources);
    return get(actor, id);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = IOException.class)
  public void exportMarkdown(String actor, long id, long version, DownloadTarget target)
      throws IOException {
    export(actor, id, version, null, false, target);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = IOException.class)
  public void export(
      String actor,
      long id,
      long expectedVersion,
      Long expectedAttachmentVersion,
      boolean archive,
      DownloadTarget target)
      throws IOException {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    var snapshot = attachments.forExport(actor, id, expectedAttachmentVersion);
    var note =
        jdbc.queryForObject(
            "SELECT id,title,content,version,updated_at FROM personal_note WHERE id=? AND"
                + " owner_id=?",
            NoteService::readNote,
            id,
            account.id());
    if (note.version() != expectedVersion) throw ApiException.conflict();
    var projection = masking.projection(actor);
    if (archive && projection.restricted())
      throw new ApiException(403, "脱敏模式下无法打包附件原件，请导出 Markdown。");
    String title = oneLine(projection.mask(note.title()));
    String safe = safeFilenamePart(title, 55);
    String baseName = "笔记-" + id + (safe.isBlank() ? "" : "-" + safe);
    String origin = originMarkdown(origins.detail(actor, id), projection);
    byte[] bytes =
        ("# "
                + literal(title)
                + "\n\n"
                + projection.mask(note.content())
                + "\n"
                + origin
                + attachmentMarkdown(snapshot.attachments(), archive, projection))
            .getBytes(StandardCharsets.UTF_8);
    projection.record("NOTE_EXPORT");
    if (archive) {
      var files =
          snapshot.attachments().stream()
              .filter(NoteAttachmentService.Attachment::canDownload)
              .toList();
      NoteExportArchive.requireCapacity(files.stream().mapToLong(item -> item.byteSize()).sum());
      try (var bundle = new NoteExportArchive()) {
        bundle.markdown(baseName + ".md", bytes);
        for (var item : files) {
          attachments.writeOriginal(actor, id, item, bundle.attachment(attachmentPath(item)));
          bundle.finishAttachment();
        }
        if (!snapshot.equals(attachments.forExport(actor, id, snapshot.version())))
          throw ApiException.conflict();
        bundle.deliver(baseName + ".zip", target);
      }
    } else {
      if (!snapshot.equals(attachments.forExport(actor, id, snapshot.version())))
        throw ApiException.conflict();
      DownloadBudget.beforeResponse();
      var output = target.begin(baseName + ".md", bytes.length);
      output.write(bytes);
      output.flush();
      DownloadBudget.duringTransfer();
    }
    audit.record(
        actor,
        archive ? "NOTE_ARCHIVE_EXPORTED" : "NOTE_MARKDOWN_EXPORTED",
        "NOTE",
        id + ":" + note.version());
    accounts.require(actor);
  }

  private static String oneLine(String text) {
    return text.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " ");
  }

  private static String safeFilenamePart(String text, int limit) {
    return oneLine(text)
        .replaceAll("[\\\\/:*?\"<>|]", "_")
        .strip()
        .codePoints()
        .limit(limit)
        .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
        .toString();
  }

  private static String attachmentPath(NoteAttachmentService.Attachment item) {
    String filename = item.filename();
    int dot = filename.lastIndexOf('.');
    String suffix = dot > 0 ? filename.substring(dot) : "";
    if (!suffix.matches("\\.[a-zA-Z0-9]{1,12}")) suffix = "";
    String stem =
        safeFilenamePart(filename.substring(0, filename.length() - suffix.length()), 48)
            .replaceFirst("[. ]+$", "");
    return "attachments/" + item.id() + "-" + stem + suffix;
  }

  private String attachmentMarkdown(
      List<NoteAttachmentService.Attachment> items,
      boolean archive,
      cn.zhixu.knowledge.security.SensitiveOutput.Projection projection) {
    var text = new StringBuilder();
    for (var item : items) {
      if (!item.available()) continue;
      if (text.isEmpty()) text.append("\n## 附件\n\n");
      text.append("- ")
          .append(literal(oneLine(projection.mask(item.title()))))
          .append("（")
          .append(literal(oneLine(projection.mask(item.filename()))))
          .append("，版本 ")
          .append(item.revision())
          .append("）");
      if (archive && item.canDownload()) {
        String path =
            org.springframework.web.util.UriUtils.encodePath(
                attachmentPath(item), StandardCharsets.UTF_8);
        text.append(" [打开包内文件](<").append(path).append(">)");
      }
      text.append('\n');
    }
    return text.toString();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public long create(String actor, String title, String content) {
    long id =
        ids.insert(
            "INSERT INTO personal_note(owner_id,title,content) VALUES (?,?,?)",
            origins.user(actor),
            title,
            content);
    snapshot(id);
    audit.record(actor, "NOTE_CREATED", "NOTE", id);
    origins.user(actor);
    return id;
  }

  void requireUnmasked(String actor, Note saved) {
    if (saved.restricted()) throw ApiException.hidden();
    var projection = masking.projection(actor);
    if (!saved.title().equals(projection.mask(saved.title()))
        || !saved.content().equals(projection.mask(saved.content())))
      throw new ApiException(403, "该笔记包含已脱敏内容，仅可阅读和导出脱敏文本。");
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Note update(String actor, long id, String title, String content, long version) {
    requireOwned(actor, id, List.of());
    if (masking.enabled()) {
      var saved = get(actor, id);
      if (saved.version() != version) throw ApiException.conflict();
      requireUnmasked(actor, saved);
    }
    if (jdbc.update(
            "UPDATE personal_note SET"
                + " title=?,content=?,version=version+1,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?"
                + " AND version=?",
            title,
            content,
            id,
            version)
        != 1) throw ApiException.conflict();
    snapshot(id);
    audit.record(actor, "NOTE_UPDATED", "NOTE", id);
    origins.user(actor);
    var current = get(actor, id);
    if (current.restricted()) throw ApiException.hidden();
    return current;
  }

  public List<Revision> history(String actor, long id) {
    requireOwned(actor, id, List.of());
    return jdbc.query(
        "SELECT version,title,created_at FROM note_revision WHERE note_id=? ORDER BY version DESC"
            + " LIMIT 50",
        (row, index) ->
            new Revision(row.getLong(1), row.getString(2), row.getTimestamp(3).toInstant()),
        id);
  }

  public Note revision(String actor, long id, long version) {
    boolean derived = requireOwned(actor, id, List.of());
    return withOrigin(revisionSnapshot(id, version), derived);
  }

  private Note revisionSnapshot(long id, long version) {
    var versions =
        jdbc.query(
            "SELECT r.note_id,r.title,r.content,r.version,r.created_at,"
                + NoteWritingProvenance.boundSql("n")
                + ",FALSE FROM note_revision r JOIN personal_note n ON n.id=r.note_id"
                + " WHERE r.note_id=? AND r.version=?",
            NoteService::readWritingState,
            id,
            version);
    if (versions.isEmpty()) throw ApiException.hidden();
    return versions.getFirst();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Note restore(String actor, long id, long currentVersion, long targetVersion) {
    return restore(actor, id, currentVersion, targetVersion, null);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Note restore(String actor, long id, long currentVersion, long targetVersion, UUID key) {
    // The note lock serializes restoration, update and deletion. Read the receipt only once the
    // current actor's ownership and live source access have passed.
    requireOwned(actor, id, List.of());
    if (key != null) {
      boolean derived = origins.requireReadable(actor, id);
      var matches =
          jdbc.query(
              "SELECT current_version,target_version,result_version FROM note_restore_request"
                  + " WHERE note_id=? AND request_key=?",
              (row, index) -> new RestoreRequest(row.getLong(1), row.getLong(2), row.getLong(3)),
              id,
              key.toString());
      if (!matches.isEmpty()) {
        var receipt = matches.getFirst();
        if (receipt.currentVersion() != currentVersion || receipt.targetVersion() != targetVersion)
          throw new ApiException(409, "恢复请求标识已用于不同版本");
        return withOrigin(revisionSnapshot(id, receipt.resultVersion()), derived);
      }
    }
    var previous = revisionSnapshot(id, targetVersion);
    Note restored = update(actor, id, previous.title(), previous.content(), currentVersion);
    if (restored.restricted()) throw ApiException.hidden();
    audit.record(actor, "NOTE_VERSION_RESTORED", "NOTE", id + ":" + targetVersion);
    if (key != null)
      jdbc.update(
          "INSERT INTO note_restore_request(note_id,request_key,current_version,target_version,"
              + "result_version) VALUES (?,?,?,?,?)",
          id,
          key.toString(),
          currentVersion,
          targetVersion,
          restored.version());
    origins.user(actor);
    return restored;
  }

  private boolean requireOwned(String actor, long id, List<NoteWritingProvenance.Source> extra) {
    long uid = origins.user(actor);
    String sql = "SELECT id FROM personal_note WHERE id=? AND owner_id=?";
    if (jdbc.queryForList(sql, Long.class, id, uid).isEmpty()) throw ApiException.hidden();
    var libraries = writing.lockLibraries(id, extra);
    if (jdbc.queryForList(sql + " FOR UPDATE", Long.class, id, uid).isEmpty())
      throw ApiException.hidden();
    if (!writing.coveredBy(id, extra, libraries)) throw ApiException.conflict();
    writing.requireReadable(actor, id);
    boolean derived = origins.requireReadable(actor, id);
    if (!derived
        && !jdbc.queryForList(
                "SELECT note_id FROM personal_note_origin WHERE note_id=?", Long.class, id)
            .isEmpty()) throw ApiException.hidden();
    return derived;
  }

  private String literal(String text) {
    return text.replace("\\", "\\\\").replaceAll("([`*_{}\\[\\]()#+.!<>|~-])", "\\\\$1");
  }

  private String originMarkdown(
      NoteOriginService.Origin origin,
      cn.zhixu.knowledge.security.SensitiveOutput.Projection projection) {
    if (origin == null) return "";
    var text =
        new StringBuilder("\n## 问答来源\n\nAI来源标记：")
            .append(origin.engine().equals("mock-v1") ? "模拟模型" : "AI生成")
            .append("\n\n模型：")
            .append(literal(origin.engine()))
            .append("\n\n生成时间：")
            .append(origin.generatedAt())
            .append("\n\n策略：")
            .append(origin.strategy())
            .append("\n\n");
    for (var e : origin.evidence())
      text.append("来源：")
          .append(literal(projection.mask(e.title())))
          .append("；资料ID：")
          .append(e.documentId())
          .append("；版本：")
          .append(e.version())
          .append("\n\n")
          .append(literal(projection.mask(e.snippet())))
          .append("\n\n");
    return text.toString();
  }

  private void snapshot(long id) {
    jdbc.update(
        "INSERT INTO note_revision(note_id,version,title,content,created_at)"
            + " SELECT id,version,title,content,updated_at FROM personal_note WHERE id=?",
        id);
  }
}
