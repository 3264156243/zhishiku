package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ClassificationService {
  public record Folder(long id, Long parentId, String name, long version) {}

  public record Tag(long id, String name, long version) {}

  public record Organization(Long folderId, List<Long> tagIds, long version) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final DocumentMetadataService metadata;
  private final DocumentMetadataHistoryService history;

  public ClassificationService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      AuditService audit,
      DocumentMetadataService metadata,
      DocumentMetadataHistoryService history) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
    this.metadata = metadata;
    this.history = history;
  }

  private void write(String actor, long library) {
    content.lock(library);
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    if (!content.has(library, account.id(), "EDIT")) throw ApiException.forbidden();
    content.requireWritable(library);
  }

  public List<Folder> folders(String actor, long library) {
    content.role(library, accounts.require(actor).id());
    return folderRows(library);
  }

  private List<Folder> folderRows(long library) {
    return jdbc.query(
        "SELECT id,parent_id,name,version FROM library_folder WHERE library_id=? ORDER BY name,id",
        (row, index) ->
            new Folder(
                row.getLong(1), row.getObject(2, Long.class), row.getString(3), row.getLong(4)),
        library);
  }

  public List<Tag> tags(String actor, long library) {
    content.role(library, accounts.require(actor).id());
    return jdbc.query(
        "SELECT id,name,version FROM library_tag WHERE library_id=? ORDER BY name,id",
        (row, index) -> new Tag(row.getLong(1), row.getString(2), row.getLong(3)),
        library);
  }

  @Transactional
  public long folder(String actor, long library, Long id, String name, Long parent, long version) {
    write(actor, library);
    String normalized = name.strip();
    if (normalized.isEmpty() || normalized.codePointCount(0, normalized.length()) > 100)
      throw new ApiException(400, "目录名称需1至100字符");
    requireFolder(library, parent);
    long duplicates =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM library_folder WHERE library_id=? AND LOWER(name)=LOWER(?) AND"
                + " (parent_id=? OR (parent_id IS NULL AND ? IS NULL)) AND id<>?",
            Long.class,
            library,
            normalized,
            parent,
            parent,
            id == null ? -1 : id);
    if (duplicates > 0) throw new ApiException(409, "同级目录名称已存在");
    long result;
    if (id == null) {
      if (folderRows(library).size() >= 500) throw new ApiException(409, "单库目录已达到500个上限");
      result =
          content.insert(
              "INSERT INTO library_folder(library_id,parent_id,name) VALUES (?,?,?)",
              library,
              parent,
              normalized);
    } else {
      if (jdbc.update(
              "UPDATE library_folder SET name=?,parent_id=?,version=version+1 WHERE id=? AND"
                  + " library_id=? AND version=?",
              normalized,
              parent,
              id,
              library,
              version)
          != 1) throw ApiException.conflict();
      result = id;
    }
    validateTree(folderRows(library));
    audit.record(actor, "FOLDER_SAVED", "LIBRARY", library);
    return result;
  }

  private void validateTree(List<Folder> folders) {
    Map<Long, Folder> index =
        folders.stream().collect(Collectors.toMap(Folder::id, Function.identity()));
    for (Folder folder : folders) {
      var visited = new HashSet<Long>();
      Folder current = folder;
      while (current != null) {
        if (!visited.add(current.id())) throw new ApiException(409, "目录不能移动到自身或后代目录");
        if (visited.size() > 10) throw new ApiException(409, "目录最多支持10级");
        current = current.parentId() == null ? null : index.get(current.parentId());
      }
    }
  }

  private void requireFolder(long library, Long folder) {
    if (folder != null
        && jdbc.queryForObject(
                "SELECT COUNT(*) FROM library_folder WHERE id=? AND library_id=?",
                Long.class,
                folder,
                library)
            != 1) throw ApiException.hidden();
  }

  @Transactional
  public void deleteFolder(String actor, long library, long id, long version) {
    write(actor, library);
    requireFolder(library, id);
    if (jdbc.queryForObject("SELECT COUNT(*) FROM library_folder WHERE parent_id=?", Long.class, id)
            > 0
        || jdbc.queryForObject(
                "SELECT COUNT(*) FROM knowledge_document WHERE folder_id=?", Long.class, id)
            > 0) throw new ApiException(409, "请先移出资料与子目录，回收站资料也保留目录关联");
    if (jdbc.update(
            "DELETE FROM library_folder WHERE id=? AND library_id=? AND version=?",
            id,
            library,
            version)
        != 1) throw ApiException.conflict();
    audit.record(actor, "FOLDER_DELETED", "LIBRARY", library);
  }

  @Transactional
  public long tag(String actor, long library, Long id, String name, long version) {
    write(actor, library);
    String normalized = name.strip();
    if (normalized.isEmpty() || normalized.codePointCount(0, normalized.length()) > 50)
      throw new ApiException(400, "标签名称需1至50字符");
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM library_tag WHERE library_id=? AND LOWER(name)=LOWER(?) AND"
                + " id<>?",
            Long.class,
            library,
            normalized,
            id == null ? -1 : id)
        > 0) throw new ApiException(409, "标签名称已存在");
    long result;
    if (id == null) {
      if (tags(actor, library).size() >= 200) throw new ApiException(409, "单库标签已达到200个上限");
      result =
          content.insert(
              "INSERT INTO library_tag(library_id,name) VALUES (?,?)", library, normalized);
    } else {
      if (jdbc.update(
              "UPDATE library_tag SET name=?,version=version+1 WHERE id=? AND library_id=? AND"
                  + " version=?",
              normalized,
              id,
              library,
              version)
          != 1) throw ApiException.conflict();
      result = id;
    }
    audit.record(actor, "TAG_SAVED", "LIBRARY", library);
    return result;
  }

  @Transactional
  public void deleteTag(String actor, long library, long id, long version) {
    write(actor, library);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM library_tag WHERE id=? AND library_id=? AND version=?",
            Long.class,
            id,
            library,
            version)
        != 1) throw ApiException.conflict();
    jdbc.update("DELETE FROM document_tag WHERE tag_id=?", id);
    jdbc.update("DELETE FROM library_tag WHERE id=?", id);
    audit.record(actor, "TAG_DELETED", "LIBRARY", library);
  }

  public Organization organization(String actor, long document) {
    content.requireReadable(document, accounts.require(actor).id());
    return jdbc.queryForObject(
        "SELECT folder_id,version FROM knowledge_document WHERE id=?",
        (row, index) ->
            new Organization(
                row.getObject(1, Long.class),
                jdbc.query(
                    "SELECT tag_id FROM document_tag WHERE document_id=? ORDER BY tag_id",
                    (tag, position) -> tag.getLong(1),
                    document),
                row.getLong(2)),
        document);
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void organize(String actor, long document, Long folder, List<Long> tagIds, long version) {
    var target = content.metadata(document);
    write(actor, target.libraryId());
    content.requireReadable(document, accounts.require(actor).id());
    requireFolder(target.libraryId(), folder);
    if (tagIds == null) throw new ApiException(400, "请提供有效标签列表");
    var unique = new HashSet<>(tagIds);
    if (unique.size() > 20 || unique.contains(null)) throw new ApiException(400, "每份资料最多关联20个有效标签");
    for (long tag : unique) {
      if (jdbc.queryForObject(
              "SELECT COUNT(*) FROM library_tag WHERE id=? AND library_id=?",
              Long.class,
              tag,
              target.libraryId())
          != 1) throw ApiException.hidden();
    }
    var before = history.capture(document);
    if (jdbc.update(
            "UPDATE knowledge_document SET folder_id=?,version=version+1 WHERE id=? AND version=?"
                + " AND deleted_at IS NULL",
            folder,
            document,
            version)
        != 1) throw ApiException.conflict();
    history.ensureClassificationInitial(document, before);
    jdbc.update("DELETE FROM document_tag WHERE document_id=?", document);
    for (long tag : unique.stream().sorted().toList())
      jdbc.update("INSERT INTO document_tag(document_id,tag_id) VALUES (?,?)", document, tag);
    metadata.touch(document);
    history.record(actor, document, "CLASSIFICATION_SAVED", before);
    audit.record(actor, "DOCUMENT_ORGANIZED", "DOCUMENT", document);
  }
}
