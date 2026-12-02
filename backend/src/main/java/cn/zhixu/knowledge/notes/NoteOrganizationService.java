package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import java.text.Normalizer;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class NoteOrganizationService {
  public record Group(long id, String kind, String name, long version) {}

  public record Organization(long version, Long folderId, List<Long> tagIds) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository ids;
  private final NoteOriginService security;
  private final AuditService audit;

  public NoteOrganizationService(
      JdbcTemplate jdbc, ContentRepository ids, NoteOriginService security, AuditService audit) {
    this.jdbc = jdbc;
    this.ids = ids;
    this.security = security;
    this.audit = audit;
  }

  private long lock(String actor) {
    long uid = security.user(actor);
    jdbc.queryForObject("SELECT id FROM app_user WHERE id=? FOR UPDATE", Long.class, uid);
    security.user(actor);
    return uid;
  }

  private String name(String input) {
    String s = Normalizer.normalize(input == null ? "" : input.strip(), Normalizer.Form.NFC);
    if (s.isEmpty()
        || s.codePointCount(0, s.length()) > 60
        || s.codePoints().anyMatch(Character::isISOControl))
      throw new ApiException(400, "名称为1至60个字符，不含控制字符");
    return s;
  }

  private Group row(java.sql.ResultSet r, int n) throws java.sql.SQLException {
    return new Group(
        r.getLong("id"), r.getString("kind"), r.getString("name"), r.getLong("version"));
  }

  private Group owned(long uid, long id, String kind) {
    var rows =
        jdbc.query(
            "SELECT * FROM personal_note_group WHERE id=? AND owner_id=?", this::row, id, uid);
    if (rows.isEmpty() || (kind != null && !rows.getFirst().kind().equals(kind)))
      throw ApiException.hidden();
    return rows.getFirst();
  }

  public List<Group> groups(String actor) {
    long uid = security.user(actor);
    var rows =
        jdbc.query(
            "SELECT * FROM personal_note_group WHERE owner_id=? ORDER BY kind,name,id",
            this::row,
            uid);
    security.user(actor);
    return rows;
  }

  public Group create(String actor, String kind, String input) {
    if (!List.of("FOLDER", "TAG").contains(kind == null ? "" : kind))
      throw new ApiException(400, "分类类型无效");
    long uid = lock(actor);
    String name = name(input);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM personal_note_group WHERE owner_id=? AND kind=?",
            Long.class,
            uid,
            kind)
        >= 100) throw new ApiException(409, "每人最多100个文件夹和100个标签");
    long id;
    try {
      id =
          ids.insert(
              "INSERT INTO personal_note_group(owner_id,kind,name,name_key) VALUES (?,?,?,?)",
              uid,
              kind,
              name,
              name.toLowerCase(Locale.ROOT));
    } catch (DuplicateKeyException e) {
      throw new ApiException(409, "已存在同名分类");
    }
    audit.record(actor, "NOTE_GROUP_CREATED", "NOTE_GROUP", id);
    security.user(actor);
    return owned(uid, id, kind);
  }

  public Group rename(String actor, long id, long version, String input) {
    long uid = lock(actor);
    var group = owned(uid, id, null);
    if (group.version() != version) throw ApiException.conflict();
    String name = name(input);
    try {
      jdbc.update(
          "UPDATE personal_note_group SET name=?,name_key=?,version=version+1 WHERE id=?",
          name,
          name.toLowerCase(Locale.ROOT),
          id);
    } catch (DuplicateKeyException e) {
      throw new ApiException(409, "已存在同名分类");
    }
    audit.record(actor, "NOTE_GROUP_RENAMED", "NOTE_GROUP", id);
    security.user(actor);
    return owned(uid, id, null);
  }

  public void delete(String actor, long id, long version) {
    long uid = lock(actor);
    var group = owned(uid, id, null);
    if (group.version() != version) throw ApiException.conflict();
    String table = group.kind().equals("FOLDER") ? "personal_note_folder" : "personal_note_tag";
    String column = group.kind().equals("FOLDER") ? "folder_id" : "tag_id";
    // No content deletion or content revision change; invalidate stale organization drafts.
    jdbc.update(
        "UPDATE personal_note SET organization_version=organization_version+1 WHERE owner_id=? AND"
            + " id IN (SELECT note_id FROM "
            + table
            + " WHERE "
            + column
            + "=?)",
        uid,
        id);
    jdbc.update("DELETE FROM personal_note_group WHERE id=? AND owner_id=?", id, uid);
    audit.record(actor, "NOTE_GROUP_REMOVED", "NOTE_GROUP", id);
    security.user(actor);
  }

  private long requireNote(long uid, long note) {
    var versions =
        jdbc.query(
            "SELECT organization_version FROM personal_note WHERE id=? AND owner_id=? FOR UPDATE",
            (r, n) -> r.getLong(1),
            note,
            uid);
    if (versions.isEmpty()) throw ApiException.hidden();
    return versions.getFirst();
  }

  private Organization value(long uid, long note, long version) {
    var folder =
        jdbc.query(
            "SELECT folder_id FROM personal_note_folder WHERE note_id=? AND owner_id=?",
            (r, n) -> r.getLong(1),
            note,
            uid);
    var tags =
        jdbc.query(
            "SELECT tag_id FROM personal_note_tag WHERE note_id=? AND owner_id=? ORDER BY tag_id",
            (r, n) -> r.getLong(1),
            note,
            uid);
    return new Organization(version, folder.isEmpty() ? null : folder.getFirst(), tags);
  }

  public Organization get(String actor, long note) {
    long uid = lock(actor);
    long version = requireNote(uid, note);
    var result = value(uid, note, version);
    security.user(actor);
    return result;
  }

  public Organization assign(String actor, long note, long version, Long folder, List<Long> tags) {
    if (tags == null
        || tags.size() > 10
        || tags.stream().anyMatch(x -> x == null || x < 1)
        || new HashSet<>(tags).size() != tags.size()) throw new ApiException(400, "每篇笔记最多10个不重复标签");
    long uid = lock(actor);
    if (folder != null) owned(uid, folder, "FOLDER");
    for (long tag : tags) owned(uid, tag, "TAG");
    if (requireNote(uid, note) != version) throw ApiException.conflict();
    jdbc.update("DELETE FROM personal_note_folder WHERE note_id=?", note);
    jdbc.update("DELETE FROM personal_note_tag WHERE note_id=?", note);
    if (folder != null)
      jdbc.update(
          "INSERT INTO personal_note_folder(note_id,owner_id,folder_id) VALUES (?,?,?)",
          note,
          uid,
          folder);
    for (long tag : tags)
      jdbc.update(
          "INSERT INTO personal_note_tag(note_id,owner_id,tag_id) VALUES (?,?,?)", note, uid, tag);
    jdbc.update(
        "UPDATE personal_note SET organization_version=organization_version+1 WHERE id=?", note);
    audit.record(actor, "NOTE_ORGANIZATION_UPDATED", "NOTE", note);
    security.user(actor);
    return value(uid, note, version + 1);
  }

  public void deleteNote(String actor, long note, long version) {
    long uid = lock(actor);
    var versions =
        jdbc.query(
            "SELECT version FROM personal_note WHERE id=? AND owner_id=? FOR UPDATE",
            (r, n) -> r.getLong(1),
            note,
            uid);
    if (versions.isEmpty()) throw ApiException.hidden();
    if (versions.getFirst() != version) throw ApiException.conflict();
    jdbc.update("DELETE FROM note_revision WHERE note_id=?", note);
    jdbc.update("DELETE FROM personal_note WHERE id=? AND owner_id=?", note, uid);
    audit.record(actor, "NOTE_REMOVED", "NOTE", note);
    security.user(actor);
  }

  public void validateFilters(String actor, Long folder, Long tag) {
    long uid = security.user(actor);
    if (folder != null && folder != 0) owned(uid, folder, "FOLDER");
    if (tag != null) owned(uid, tag, "TAG");
  }
}
