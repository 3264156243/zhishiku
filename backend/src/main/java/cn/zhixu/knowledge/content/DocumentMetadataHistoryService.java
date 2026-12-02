package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Explicit metadata saves only. No write/delete/rollback history API is exposed. */
@Service
public class DocumentMetadataHistoryService {
  public record ClassificationTag(long id, String name) {}

  public record Snapshot(
      String title,
      String source,
      String attribution,
      Instant effectiveFrom,
      Instant expiresAt,
      Long replacementDocumentId,
      String replacementTitle,
      boolean replacementRestricted,
      long documentVersion,
      boolean classificationCaptured,
      Long folderId,
      String folderPath,
      List<ClassificationTag> tags,
      boolean securityLevelCaptured,
      String securityLevel) {
    public Snapshot {
      tags = List.copyOf(tags);
    }
  }

  public record Entry(
      long id,
      String kind,
      String actorName,
      Instant recordedAt,
      Snapshot before,
      Snapshot after,
      List<String> changedFields) {}

  public record Page(long documentId, long total, int page, int size, List<Entry> items) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final Clock clock;
  private final ObjectMapper json;

  public DocumentMetadataHistoryService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      Clock clock,
      ObjectMapper json) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.clock = clock;
    this.json = json;
  }

  private long user(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    return account.id();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Snapshot capture(long document) {
    record Current(Snapshot metadata, long library, Long folder) {}
    var current =
        jdbc.queryForObject(
            "SELECT d.title,COALESCE(m.source,'') AS source,COALESCE(m.attribution,'') AS"
                + " attribution,"
                + " m.effective_from,m.expires_at,m.replacement_document_id,d.version,d.library_id,d.folder_id,m.security_level"
                + " FROM knowledge_document d LEFT JOIN document_metadata m ON m.document_id=d.id"
                + " WHERE d.id=?",
            (row, index) ->
                new Current(
                    new Snapshot(
                        row.getString("title"),
                        row.getString("source"),
                        row.getString("attribution"),
                        date(row, "effective_from"),
                        date(row, "expires_at"),
                        row.getObject("replacement_document_id", Long.class),
                        null,
                        false,
                        row.getLong("version"),
                        false,
                        null,
                        null,
                        List.of(),
                        true,
                        row.getString("security_level")),
                    row.getLong("library_id"),
                    row.getObject("folder_id", Long.class)),
            document);
    var base = current.metadata();
    String folderPath = folderPath(current.library(), current.folder());
    var tags =
        jdbc.query(
            "SELECT t.id,t.name FROM document_tag dt JOIN library_tag t ON t.id=dt.tag_id"
                + " WHERE dt.document_id=? AND t.library_id=? ORDER BY t.id",
            (row, index) -> new ClassificationTag(row.getLong(1), row.getString(2)),
            document,
            current.library());
    return new Snapshot(
        base.title(),
        base.source(),
        base.attribution(),
        base.effectiveFrom(),
        base.expiresAt(),
        base.replacementDocumentId(),
        null,
        false,
        base.documentVersion(),
        true,
        current.folder(),
        folderPath,
        tags,
        base.securityLevelCaptured(),
        base.securityLevel());
  }

  private String folderPath(long library, Long folder) {
    if (folder == null) return null;
    record Folder(Long parent, String name) {}
    var folders = new HashMap<Long, Folder>();
    jdbc.query(
        "SELECT id,parent_id,name FROM library_folder WHERE library_id=?",
        row -> {
          folders.put(row.getLong(1), new Folder(row.getObject(2, Long.class), row.getString(3)));
        },
        library);
    var parts = new ArrayList<String>();
    var visited = new LinkedHashSet<Long>();
    Long cursor = folder;
    while (cursor != null) {
      var value = folders.get(cursor);
      if (value == null || !visited.add(cursor) || visited.size() > 10)
        throw new ApiException(503, "资料目录关联异常，请联系管理员核查");
      parts.add(value.name());
      cursor = value.parent();
    }
    Collections.reverse(parts);
    return String.join(" / ", parts);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void ensureInitial(long document, Snapshot before) {
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_metadata_history WHERE document_id=?",
            Long.class,
            document)
        == 0) append(document, "INITIAL_BASELINE", null, null, null, before);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void ensureClassificationInitial(long document, Snapshot before) {
    if (!before.classificationCaptured())
      throw new IllegalArgumentException("Classification baseline requires an observed snapshot");
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_metadata_history WHERE document_id=?"
                + " AND after_classification_captured=TRUE",
            Long.class,
            document)
        == 0) append(document, "CLASSIFICATION_BASELINE", null, null, null, before);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void record(String actor, long document, String kind, Snapshot before) {
    if (!List.of("METADATA_SAVED", "VALIDITY_SAVED", "CLASSIFICATION_SAVED").contains(kind))
      throw new IllegalArgumentException("Unsupported metadata history event");
    long actorId = user(actor);
    String actorName =
        jdbc.queryForObject("SELECT display_name FROM app_user WHERE id=?", String.class, actorId);
    append(document, kind, actorId, actorName, before, capture(document));
  }

  private static LocalDateTime utc(Instant value) {
    return value == null ? null : LocalDateTime.ofInstant(value, ZoneOffset.UTC);
  }

  private void append(
      long document, String kind, Long actor, String name, Snapshot before, Snapshot after) {
    jdbc.update(
        "INSERT INTO"
            + " document_metadata_history(document_id,kind,actor_user_id,actor_name,recorded_at,"
            + " before_title,before_source,before_attribution,before_effective_from,before_expires_at,"
            + " before_replacement_document_id,before_document_version,after_title,after_source,after_attribution,"
            + " after_effective_from,after_expires_at,after_replacement_document_id,after_document_version,"
            + " before_classification_captured,before_folder_id,before_folder_path,before_tags_json,"
            + " after_classification_captured,after_folder_id,after_folder_path,after_tags_json,"
            + " before_security_level_captured,before_security_level,after_security_level_captured,after_security_level)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        document,
        kind,
        actor,
        name,
        Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS)),
        before == null ? null : before.title(),
        before == null ? null : before.source(),
        before == null ? null : before.attribution(),
        before == null ? null : utc(before.effectiveFrom()),
        before == null ? null : utc(before.expiresAt()),
        before == null ? null : before.replacementDocumentId(),
        before == null ? null : before.documentVersion(),
        after.title(),
        after.source(),
        after.attribution(),
        utc(after.effectiveFrom()),
        utc(after.expiresAt()),
        after.replacementDocumentId(),
        after.documentVersion(),
        before != null && before.classificationCaptured(),
        before == null ? null : before.folderId(),
        before == null ? null : before.folderPath(),
        before == null ? null : tagsJson(before),
        after.classificationCaptured(),
        after.folderId(),
        after.folderPath(),
        tagsJson(after),
        before != null && before.securityLevelCaptured(),
        before == null ? null : before.securityLevel(),
        after.securityLevelCaptured(),
        after.securityLevel());
  }

  private String tagsJson(Snapshot snapshot) {
    if (!snapshot.classificationCaptured()) return null;
    try {
      return json.writeValueAsString(snapshot.tags());
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Cannot serialize classification snapshot", failure);
    }
  }

  private List<ClassificationTag> tagsFromJson(String value) {
    if (value == null) throw new ApiException(503, "分类历史记录异常，请联系管理员核查");
    try {
      return List.copyOf(json.readValue(value, new TypeReference<List<ClassificationTag>>() {}));
    } catch (JsonProcessingException | IllegalArgumentException | NullPointerException failure) {
      throw new ApiException(503, "分类历史记录异常，请联系管理员核查");
    }
  }

  private void owner(String actor, long document, long library) {
    long user = user(actor);
    content.requireReadable(document, user);
    if (!content.canManage(library, user)) throw ApiException.forbidden();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Page list(String actor, long document, int page, int size) {
    user(actor);
    if (page < 0 || size < 1 || size > 50) throw new ApiException(400, "页码不能小于0，每页数量需在1至50之间");
    var initial = content.metadata(document);
    content.lock(initial.libraryId());
    owner(actor, document, initial.libraryId());
    long total =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_metadata_history WHERE document_id=?",
            Long.class,
            document);
    var raw =
        jdbc.query(
            "SELECT * FROM document_metadata_history WHERE document_id=? ORDER BY id DESC LIMIT ?"
                + " OFFSET ?",
            (row, index) ->
                new Entry(
                    row.getLong("id"),
                    row.getString("kind"),
                    row.getString("actor_name"),
                    row.getTimestamp("recorded_at").toInstant(),
                    snapshot(row, "before_"),
                    snapshot(row, "after_"),
                    List.of()),
            document,
            size,
            (long) page * size);
    // Resolve current captions once for this page. Never store or expose historical target titles.
    var ids = new LinkedHashSet<Long>();
    for (var entry : raw) {
      if (entry.before() != null && entry.before().replacementDocumentId() != null)
        ids.add(entry.before().replacementDocumentId());
      if (entry.after().replacementDocumentId() != null)
        ids.add(entry.after().replacementDocumentId());
    }
    Map<Long, String> visibleTargets = new HashMap<>();
    if (!ids.isEmpty()) {
      var arguments = new ArrayList<Object>();
      long uid = user(actor);
      arguments.add(uid);
      arguments.add(uid);
      arguments.add(initial.libraryId());
      arguments.addAll(ids);
      jdbc.query(
          "SELECT d.id,d.title FROM knowledge_document d JOIN knowledge_library l ON"
              + " l.id=d.library_id JOIN "
              + LibraryMembershipSql.FOR_USER
              + " m ON m.library_id=l.id"
              + " WHERE d.library_id=? AND d.id IN ("
              + String.join(",", Collections.nCopies(ids.size(), "?"))
              + ") AND "
              + ContentRepository.VISIBLE,
          row -> {
            visibleTargets.put(row.getLong(1), row.getString(2));
          },
          arguments.toArray());
    }
    var entries =
        raw.stream()
            .map(
                entry ->
                    new Entry(
                        entry.id(),
                        entry.kind(),
                        entry.actorName(),
                        entry.recordedAt(),
                        redact(entry.before(), visibleTargets),
                        redact(entry.after(), visibleTargets),
                        changed(entry.before(), entry.after())))
            .toList();
    owner(actor, document, initial.libraryId());
    return new Page(document, total, page, size, entries);
  }

  private static Instant date(ResultSet row, String column) throws SQLException {
    var value = row.getObject(column, LocalDateTime.class);
    return value == null ? null : value.toInstant(ZoneOffset.UTC);
  }

  private Snapshot snapshot(ResultSet row, String prefix) throws SQLException {
    Long version = row.getObject(prefix + "document_version", Long.class);
    return version == null
        ? null
        : new Snapshot(
            row.getString(prefix + "title"),
            row.getString(prefix + "source"),
            row.getString(prefix + "attribution"),
            date(row, prefix + "effective_from"),
            date(row, prefix + "expires_at"),
            row.getObject(prefix + "replacement_document_id", Long.class),
            null,
            false,
            version,
            row.getBoolean(prefix + "classification_captured"),
            row.getObject(prefix + "folder_id", Long.class),
            row.getString(prefix + "folder_path"),
            row.getBoolean(prefix + "classification_captured")
                ? tagsFromJson(row.getString(prefix + "tags_json"))
                : List.of(),
            row.getBoolean(prefix + "security_level_captured"),
            row.getString(prefix + "security_level"));
  }

  private static Snapshot redact(Snapshot snapshot, Map<Long, String> visible) {
    if (snapshot == null) return null;
    Long replacement = snapshot.replacementDocumentId();
    boolean restricted = replacement != null && !visible.containsKey(replacement);
    return new Snapshot(
        snapshot.title(),
        snapshot.source(),
        snapshot.attribution(),
        snapshot.effectiveFrom(),
        snapshot.expiresAt(),
        restricted ? null : replacement,
        replacement == null || restricted ? null : visible.get(replacement),
        restricted,
        snapshot.documentVersion(),
        snapshot.classificationCaptured(),
        snapshot.folderId(),
        snapshot.folderPath(),
        snapshot.tags(),
        snapshot.securityLevelCaptured(),
        snapshot.securityLevel());
  }

  private static List<String> changed(Snapshot before, Snapshot after) {
    if (before == null) return List.of();
    var fields = new ArrayList<String>();
    if (!Objects.equals(before.title(), after.title())) fields.add("title");
    if (!Objects.equals(before.source(), after.source())) fields.add("source");
    if (!Objects.equals(before.attribution(), after.attribution())) fields.add("attribution");
    if (before.securityLevelCaptured() != after.securityLevelCaptured()
        || before.securityLevelCaptured()
            && !Objects.equals(before.securityLevel(), after.securityLevel()))
      fields.add("securityLevel");
    if (!Objects.equals(before.effectiveFrom(), after.effectiveFrom())) fields.add("effectiveFrom");
    if (!Objects.equals(before.expiresAt(), after.expiresAt())) fields.add("expiresAt");
    if (!Objects.equals(before.replacementDocumentId(), after.replacementDocumentId()))
      fields.add("replacementDocumentId");
    if (before.classificationCaptured() != after.classificationCaptured()
        || (before.classificationCaptured()
            && (!Objects.equals(before.folderId(), after.folderId())
                || !Objects.equals(before.folderPath(), after.folderPath()))))
      fields.add("folderId");
    if (before.classificationCaptured() != after.classificationCaptured()
        || (before.classificationCaptured() && !Objects.equals(before.tags(), after.tags())))
      fields.add("tags");
    return List.copyOf(fields);
  }
}
