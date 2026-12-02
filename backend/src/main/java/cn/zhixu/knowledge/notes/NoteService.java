package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.identity.AccountService;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class NoteService {
  public record Note(
      long id, String title, String content, long version, boolean restricted, String origin) {
    public Note(long id, String title, String content, long version) {
      this(id, title, content, version, false, "MANUAL");
    }
  }

  public record Revision(long version, String title, Instant createdAt) {}

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final AuditService audit;
  private final ContentRepository ids;
  private final NoteOriginService origins;
  private final NoteOrganizationService organization;

  public NoteService(
      JdbcTemplate jdbc,
      AccountService accounts,
      AuditService audit,
      ContentRepository ids,
      NoteOriginService origins,
      NoteOrganizationService organization) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.audit = audit;
    this.ids = ids;
    this.origins = origins;
    this.organization = organization;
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
    String sql = "SELECT n.id,n.title,n.content,n.version FROM personal_note n WHERE n.owner_id=?";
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
      sql += " AND (LOCATE(?,n.title)>0 OR LOCATE(?,n.content)>0)";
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
            (r, n) ->
                visible(
                    new Note(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4)),
                    provenance.get(r.getLong(1))),
            args.toArray());
    origins.user(actor);
    return result;
  }

  private Note visible(Note n, NoteOriginService.Origin o) {
    if (o == null) return n;
    return o.restricted()
        ? new Note(n.id(), "来源受限笔记", "", n.version(), true, "CONVERSATION")
        : new Note(n.id(), n.title(), n.content(), n.version(), false, "CONVERSATION");
  }

  public Note get(String actor, long id) {
    long uid = origins.user(actor);
    var origin = origins.access(actor, id).get(id);
    var rows =
        jdbc.query(
            "SELECT id,title,content,version FROM personal_note WHERE id=? AND owner_id=?"
                + (origin == null
                    ? " AND NOT EXISTS(SELECT 1 FROM personal_note_origin o WHERE"
                        + " o.note_id=personal_note.id)"
                    : ""),
            (r, n) -> new Note(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4)),
            id,
            uid);
    if (rows.isEmpty()) throw ApiException.hidden();
    origins.user(actor);
    return visible(rows.getFirst(), origin);
  }

  @Transactional(
      isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED,
      rollbackFor = java.io.IOException.class)
  public void exportMarkdown(
      String actor, long id, long expectedVersion, cn.zhixu.knowledge.storage.DownloadTarget target)
      throws java.io.IOException {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    requireOwned(actor, id, true);
    var note =
        jdbc.queryForObject(
            "SELECT id,title,content,version FROM personal_note WHERE id=? AND owner_id=?",
            (r, n) -> new Note(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4)),
            id,
            account.id());
    if (note.version() != expectedVersion) throw ApiException.conflict();
    String title = note.title().replaceAll("[\\r\\n\\p{Cntrl}]", " ");
    String safe = title.replaceAll("[\\\\/:*?\"<>|]", "_").strip();
    safe =
        safe.codePoints()
            .limit(80)
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
            .toString();
    String appendix = originMarkdown(origins.detail(actor, id));
    byte[] bytes =
        ("# " + title + "\n\n" + note.content() + "\n" + appendix)
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    accounts.require(actor);
    // Export literal Markdown only; never resolve or bundle links, attachments or documents.
    var output = target.begin("笔记-" + id + "-" + safe + ".md", bytes.length);
    output.write(bytes);
    output.flush();
    audit.record(actor, "NOTE_MARKDOWN_EXPORTED", "NOTE", id + ":" + note.version());
    accounts.require(actor);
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

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Note update(String actor, long id, String title, String content, long version) {
    requireOwned(actor, id, true);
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
    return get(actor, id);
  }

  public List<Revision> history(String actor, long id) {
    requireOwned(actor, id, false);
    return jdbc.query(
        "SELECT version,title,created_at FROM note_revision WHERE note_id=? ORDER BY version DESC"
            + " LIMIT 50",
        (row, index) ->
            new Revision(row.getLong(1), row.getString(2), row.getTimestamp(3).toInstant()),
        id);
  }

  public Note revision(String actor, long id, long version) {
    requireOwned(actor, id, false);
    var versions =
        jdbc.query(
            "SELECT title,content FROM note_revision WHERE note_id=? AND version=?",
            (row, index) -> new Note(id, row.getString(1), row.getString(2), version),
            id,
            version);
    if (versions.isEmpty()) throw ApiException.hidden();
    return versions.getFirst();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Note restore(String actor, long id, long currentVersion, long targetVersion) {
    requireOwned(actor, id, true);
    var previous = revision(actor, id, targetVersion);
    Note restored = update(actor, id, previous.title(), previous.content(), currentVersion);
    audit.record(actor, "NOTE_VERSION_RESTORED", "NOTE", id + ":" + targetVersion);
    return restored;
  }

  private void requireOwned(String actor, long id, boolean lock) {
    boolean derived = origins.requireReadable(actor, id);
    String sql = "SELECT id FROM personal_note WHERE id=? AND owner_id=?";
    if (!derived)
      sql +=
          " AND NOT EXISTS(SELECT 1 FROM personal_note_origin o WHERE o.note_id=personal_note.id)";
    if (lock) sql += " FOR UPDATE";
    if (jdbc.query(sql, (row, index) -> row.getLong(1), id, origins.user(actor)).isEmpty()) {
      throw ApiException.hidden();
    }
  }

  private String literal(String text) {
    return text.replace("\\", "\\\\").replaceAll("([`*_{}\\[\\]()#+.!<>|~-])", "\\\\$1");
  }

  private String originMarkdown(NoteOriginService.Origin origin) {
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
          .append(literal(e.title()))
          .append("；资料ID：")
          .append(e.documentId())
          .append("；版本：")
          .append(e.version())
          .append("\n\n")
          .append(literal(e.snippet()))
          .append("\n\n");
    return text.toString();
  }

  private void snapshot(long id) {
    jdbc.update(
        "INSERT INTO note_revision(note_id,version,title,content) SELECT id,version,title,content"
            + " FROM personal_note WHERE id=?",
        id);
  }
}
