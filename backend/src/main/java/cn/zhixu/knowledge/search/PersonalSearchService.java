package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.DocumentAccessSql;
import cn.zhixu.knowledge.content.LibraryMembershipSql;
import cn.zhixu.knowledge.identity.AccountService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PersonalSearchService {
  public record History(
      long id,
      String query,
      String mode,
      Long libraryId,
      String libraryName,
      boolean scopeUnavailable,
      Instant searchedAt,
      List<Long> libraryIds,
      List<String> libraryNames) {}

  private record SavedHistory(long id, String query, String mode, List<Long> scope, Instant at) {}

  public record Favorite(
      long documentId, long libraryId, String title, String libraryName, Instant createdAt) {}

  public record Suggestion(String query) {}

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final ContentRepository content;
  private final FulltextSearchService search;
  private final AuditService audit;
  private final Clock clock;

  public PersonalSearchService(
      JdbcTemplate jdbc,
      AccountService accounts,
      ContentRepository content,
      FulltextSearchService search,
      AuditService audit,
      Clock clock) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.content = content;
    this.search = search;
    this.audit = audit;
    this.clock = clock;
  }

  private long user(String actor) {
    var value = accounts.require(actor);
    if (value.mustChangePassword()) throw ApiException.forbidden();
    return value.id();
  }

  private long lockUser(String actor) {
    long id = user(actor);
    jdbc.queryForObject("SELECT id FROM app_user WHERE id=? FOR UPDATE", Long.class, id);
    user(actor);
    return id;
  }

  private String query(String value) {
    String result = value == null ? "" : value.strip();
    if (result.isEmpty()
        || result.codePointCount(0, result.length()) > 256
        || result.codePoints().anyMatch(Character::isISOControl))
      throw new ApiException(400, "请输入1至256个字符的搜索词，不含控制字符");
    return result;
  }

  private String digest(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void remember(String actor, String input, String mode, Long library) {
    rememberScope(actor, input, mode, library == null ? List.of() : List.of(library));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void rememberScope(String actor, String input, String mode, List<Long> libraries) {
    String q = query(input);
    if (!List.of("exact", "fulltext", "semantic", "hybrid").contains(mode == null ? "" : mode)
        || libraries.size() > 100
        || libraries.stream().anyMatch(id -> id == null || id < 1)
        || libraries.stream().distinct().count() != libraries.size())
      throw new ApiException(400, "搜索范围或模式无效");
    var ordered = libraries.stream().sorted().toList();
    if (!ordered.isEmpty()) {
      if (!new HashSet<>(content.accessibleLibraryIds(user(actor), null)).containsAll(ordered))
        throw ApiException.hidden();
      for (long library : ordered) content.lock(library);
    }
    long id = lockUser(actor);
    for (long library : ordered) content.role(library, id);
    Long library = ordered.size() == 1 ? ordered.getFirst() : null;
    String scope =
        ordered.size() > 1
            ? ordered.stream().map(Objects::toString).collect(Collectors.joining(","))
            : null;
    String key = digest(q + "\u0000" + mode + "\u0000" + (scope == null ? library : scope));
    jdbc.update("DELETE FROM personal_search_history WHERE user_id=? AND query_digest=?", id, key);
    jdbc.update(
        """
        INSERT INTO personal_search_history
          (user_id,query_text,search_mode,library_id,query_digest,searched_at,scope_ids)
        VALUES (?,?,?,?,?,?,?)
        """,
        id,
        q,
        mode,
        library,
        key,
        Timestamp.from(clock.instant()),
        scope);
    var cutoff =
        jdbc.query(
            "SELECT id FROM personal_search_history WHERE user_id=? ORDER BY id DESC LIMIT 1 OFFSET"
                + " 50",
            (r, n) -> r.getLong(1),
            id);
    if (!cutoff.isEmpty())
      jdbc.update(
          "DELETE FROM personal_search_history WHERE user_id=? AND id<=?", id, cutoff.getFirst());
    audit.record(actor, "SEARCH_HISTORY_RECORDED", "USER", id);
    user(actor);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<History> history(String actor) {
    return history(actor, false);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<History> history(String actor, boolean includeSemantic) {
    long id = user(actor);
    var rows =
        jdbc.query(
            """
            SELECT id,query_text,search_mode,library_id,scope_ids,searched_at
            FROM personal_search_history WHERE user_id=?
            """
                + (includeSemantic ? "" : " AND search_mode IN ('fulltext','exact')")
                + " ORDER BY id DESC LIMIT 50",
            (row, index) -> {
              Long library = row.getObject("library_id", Long.class);
              String stored = row.getString("scope_ids");
              var ids =
                  stored == null
                      ? (library == null ? List.<Long>of() : List.of(library))
                      : Arrays.stream(stored.split(",")).map(Long::valueOf).toList();
              return new SavedHistory(
                  row.getLong("id"),
                  row.getString("query_text"),
                  row.getString("search_mode"),
                  ids,
                  row.getTimestamp("searched_at").toInstant());
            },
            id);
    var names = new java.util.HashMap<Long, String>();
    var requested = rows.stream().flatMap(row -> row.scope().stream()).distinct().sorted().toList();
    if (!requested.isEmpty()) {
      var readable = new HashSet<>(content.accessibleLibraryIds(id, null));
      var locked = requested.stream().filter(readable::contains).toList();
      for (long library : locked) content.lock(library);
      if (!locked.isEmpty()) {
        var params = new ArrayList<Object>();
        params.add(id);
        params.add(id);
        params.addAll(locked);
        jdbc.query(
            "SELECT l.id,l.name FROM knowledge_library l JOIN "
                + LibraryMembershipSql.FOR_USER
                + " m ON m.library_id=l.id WHERE l.state<>'DELETED' AND l.id IN ("
                + String.join(",", Collections.nCopies(locked.size(), "?"))
                + ")",
            row -> {
              names.put(row.getLong(1), row.getString(2));
            },
            params.toArray());
      }
    }
    var records =
        rows.stream()
            .map(
                row -> {
                  boolean hidden = !names.keySet().containsAll(row.scope());
                  var libraries = hidden ? List.<Long>of() : row.scope();
                  var titles = libraries.stream().map(names::get).toList();
                  return new History(
                      row.id(),
                      row.query(),
                      row.mode(),
                      libraries.size() == 1 ? libraries.getFirst() : null,
                      titles.size() == 1 ? titles.getFirst() : null,
                      hidden,
                      row.at(),
                      libraries,
                      titles);
                })
            .toList();
    user(actor);
    return records;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void clearHistory(String actor, Long entry) {
    long id = lockUser(actor);
    if (entry == null) jdbc.update("DELETE FROM personal_search_history WHERE user_id=?", id);
    else jdbc.update("DELETE FROM personal_search_history WHERE user_id=? AND id=?", id, entry);
    audit.record(actor, "SEARCH_HISTORY_REMOVED", "USER", id);
    user(actor);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void favorite(String actor, long document) {
    user(actor);
    var target = content.metadata(document);
    content.lock(target.libraryId());
    long id = lockUser(actor);
    content.requireReadable(document, id);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_document WHERE id=? AND status='PUBLISHED' AND"
                + " parse_state='READY' AND deleted_at IS NULL",
            Long.class,
            document)
        != 1) throw ApiException.hidden();
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM personal_document_favorite WHERE user_id=? AND document_id=?",
            Long.class,
            id,
            document)
        == 0) {
      if (jdbc.queryForObject(
              "SELECT COUNT(*) FROM personal_document_favorite WHERE user_id=?", Long.class, id)
          >= 200) throw new ApiException(409, "最多收藏200份资料，请先移除部分收藏或清空收藏");
      jdbc.update(
          "INSERT INTO personal_document_favorite(user_id,document_id,created_at) VALUES (?,?,?)",
          id,
          document,
          Timestamp.from(clock.instant()));
      audit.record(actor, "DOCUMENT_FAVORITED", "DOCUMENT", document);
    }
    user(actor);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<Favorite> favorites(String actor) {
    long id = user(actor);
    var libraries = content.accessibleLibraryIds(id, null);
    for (long library : libraries) content.lock(library);
    if (libraries.isEmpty()) {
      user(actor);
      return List.of();
    }
    var args = new java.util.ArrayList<Object>();
    args.add(id);
    args.add(id);
    args.add(id);
    args.addAll(libraries);
    var result =
        jdbc.query(
            "SELECT d.id,d.library_id,d.title,l.name,f.created_at FROM personal_document_favorite f"
                + " JOIN knowledge_document d ON d.id=f.document_id JOIN knowledge_library l ON"
                + " l.id=d.library_id JOIN "
                + LibraryMembershipSql.FOR_USER
                + " m ON m.library_id=l.id"
                + " WHERE f.user_id=? AND l.state<>'DELETED' AND"
                + " d.status='PUBLISHED' AND d.parse_state='READY' AND d.deleted_at IS NULL AND"
                + " l.id IN ("
                + String.join(",", java.util.Collections.nCopies(libraries.size(), "?"))
                + ") AND "
                + DocumentAccessSql.allowed("d", "m.user_id")
                + " ORDER BY f.created_at DESC,d.id DESC LIMIT 200",
            (r, n) ->
                new Favorite(
                    r.getLong(1),
                    r.getLong(2),
                    r.getString(3),
                    r.getString(4),
                    r.getTimestamp(5).toInstant()),
            args.toArray());
    user(actor);
    return result;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void removeFavorite(String actor, Long document) {
    long id = lockUser(actor);
    int changed =
        document == null
            ? jdbc.update("DELETE FROM personal_document_favorite WHERE user_id=?", id)
            : jdbc.update(
                "DELETE FROM personal_document_favorite WHERE user_id=? AND document_id=?",
                id,
                document);
    if (changed > 0) audit.record(actor, "DOCUMENT_FAVORITE_REMOVED", "USER", id);
    user(actor);
  }

  public List<Suggestion> suggestions(String actor, String input, Long library) {
    user(actor);
    if (input == null || input.isBlank()) return List.of();
    String q = query(input);
    return search.search(actor, q, library, null, null, 1, 5, "exact").items().stream()
        .map(item -> new Suggestion(item.title()))
        .distinct()
        .toList();
  }

  public List<Suggestion> suggestionsSelected(String actor, String input, List<Long> libraries) {
    user(actor);
    if (libraries == null || libraries.isEmpty()) throw new ApiException(400, "请选择知识库范围");
    String q = query(input);
    return search
        .searchSelected(
            actor, q, libraries, 1, 5, "exact", FulltextSearchService.Filters.defaults())
        .items()
        .stream()
        .map(item -> new Suggestion(item.title()))
        .distinct()
        .toList();
  }
}
