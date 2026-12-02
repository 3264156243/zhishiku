package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.DocumentAccessSql;
import cn.zhixu.knowledge.content.DocumentProvenanceSql;
import cn.zhixu.knowledge.content.DocumentValiditySql;
import cn.zhixu.knowledge.content.LibraryMembershipSql;
import cn.zhixu.knowledge.identity.AccountService;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FulltextSearchService {
  public record Capabilities(
      String engine,
      boolean fulltext,
      int ngramTokenSize,
      int maxQueryCodePoints,
      int maxPageSize) {}

  public record Item(
      long id,
      long libraryId,
      long authorId,
      String title,
      String filename,
      String status,
      long version,
      long byteSize,
      String parseState,
      String snippet,
      double score,
      Instant updatedAt,
      String authorName,
      String fileType,
      String validityState,
      String folderName,
      boolean bodyMatch) {}

  public record Author(long id, String displayName) {}

  public record Filters(
      String fileType,
      Long authorId,
      Instant updatedFrom,
      Instant updatedBefore,
      String sort,
      boolean includeInactive) {
    public static Filters defaults() {
      return new Filters(null, null, null, null, "relevance", false);
    }
  }

  public record Result(List<Item> items, long total, int page, int pageSize, String engine) {}

  private record Candidate(
      long id,
      long libraryId,
      long authorId,
      String title,
      String filename,
      String status,
      long version,
      long byteSize,
      String parseState,
      double score,
      Instant updatedAt,
      String authorName,
      String fileType,
      String validityState,
      String folderName) {}

  private record Snippet(String text, boolean bodyMatch) {}

  private record Query(
      String where, List<Object> arguments, List<String> terms, boolean nativeFulltext) {}

  private static final Pattern TERMS = Pattern.compile("[\\p{L}\\p{N}]+");
  private static final List<String> FILE_TYPES =
      List.of("txt", "md", "pdf", "docx", "xlsx", "pptx", "png", "jpg");
  private static final String FILE_TYPE_SQL =
      "CASE "
          + FILE_TYPES.stream()
              .map(
                  type ->
                      "WHEN LOWER(d.filename) LIKE '%."
                          + type
                          + "'"
                          + (type.equals("jpg") ? " OR LOWER(d.filename) LIKE '%.jpeg'" : "")
                          + " THEN '"
                          + type
                          + "' ")
              .collect(java.util.stream.Collectors.joining())
          + "ELSE 'other' END";
  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final Clock clock;
  private final boolean mysql;
  private final boolean nativeFulltextEnabled;
  private final int tokenSize;
  private final cn.zhixu.knowledge.analytics.UsageMetricRecorder metrics;

  public FulltextSearchService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      Clock clock,
      cn.zhixu.knowledge.analytics.UsageMetricRecorder metrics) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.clock = clock;
    this.metrics = metrics;
    try (var connection = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
      mysql = connection.getMetaData().getDatabaseProductName().equals("MySQL");
      // This legacy release has crashed inside InnoDB fts0que.cc during a real search.
      // Avoid invoking MATCH at all; SQL exceptions cannot recover a terminated server.
      nativeFulltextEnabled =
          mysql && supportsNativeFulltext(connection.getMetaData().getDatabaseProductVersion());
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot identify the configured search database", failure);
    }
    tokenSize = mysql ? jdbc.queryForObject("SELECT @@ngram_token_size", Integer.class) : 2;
  }

  public Capabilities capabilities() {
    return new Capabilities(databaseEngine(), nativeFulltextEnabled, tokenSize, 256, 50);
  }

  static boolean supportsNativeFulltext(String version) {
    return version != null && !version.isBlank() && !version.matches("8\\.0\\.17(?:\\D.*)?");
  }

  private String databaseEngine() {
    return !mysql
        ? "h2-test-double"
        : nativeFulltextEnabled ? "mysql-ngram" : "mysql-contains-compat";
  }

  private long user(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    return account.id();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Result search(
      String actor,
      String input,
      Long library,
      Long folder,
      Long tag,
      int page,
      int pageSize,
      String mode) {
    return search(actor, input, library, folder, tag, page, pageSize, mode, Filters.defaults());
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Result search(
      String actor,
      String input,
      Long library,
      Long folder,
      Long tag,
      int page,
      int pageSize,
      String mode,
      Filters filters) {
    // Internal suggestions and other engine callers do not represent an explicit search action.
    return searchForCredential(
        actor, input, library, folder, tag, page, pageSize, mode, filters, null);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Result searchTracked(
      String actor,
      String input,
      Long library,
      Long folder,
      Long tag,
      int page,
      int pageSize,
      String mode,
      Filters filters,
      String telemetryKey) {
    if (telemetryKey != null
        && !telemetryKey.matches(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
      throw new ApiException(400, "检索统计标识无效");
    var result =
        searchForCredential(
            actor, input, library, folder, tag, page, pageSize, mode, filters, null);
    if (library != null && page == 1)
      metrics.search(
          user(actor),
          library,
          result.total() == 0,
          telemetryKey == null ? null : telemetryKey.toLowerCase(Locale.ROOT));
    return result;
  }

  /** Read-only typeahead: validate the whole explicit scope even when the input is empty. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Result quick(String actor, String input, Long library, List<Long> scope, String mode) {
    long user = user(actor);
    if (library != null && scope != null) throw new ApiException(400, "请只指定一个知识库范围");
    if (scope != null && scope.isEmpty()) throw new ApiException(400, "请选择有效的知识库范围");
    String term = input == null ? "" : input.strip();
    if (term.codePoints()
        .anyMatch(cp -> Character.isISOControl(cp) || cp >= 0xd800 && cp <= 0xdfff))
      throw new ApiException(400, "搜索词不能包含控制字符");
    var libraries = scope == null ? lockedLibraries(user, library) : lockedScope(user, scope);
    var result =
        searchWithScope(
            actor, term, null, null, null, 1, 5, mode, Filters.defaults(), null, libraries, false);
    for (long id : libraries) content.role(id, user(actor));
    user(actor);
    return result;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Result searchForCredential(
      String actor,
      String input,
      Long library,
      Long folder,
      Long tag,
      int page,
      int pageSize,
      String mode,
      Filters filters,
      String credentialId) {
    return searchWithScope(
        actor,
        input,
        library,
        folder,
        tag,
        page,
        pageSize,
        mode,
        filters,
        credentialId,
        null,
        false);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Result searchSelected(
      String actor,
      String input,
      List<Long> scope,
      int page,
      int pageSize,
      String mode,
      Filters filters) {
    return searchWithScope(
        actor, input, null, null, null, page, pageSize, mode, filters, null, scope, false);
  }

  /** Internal bounded metadata snapshot, with exactly the ordinary search authorization/filters. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Result retrievalCandidates(
      String actor, List<Long> scope, Long folder, Long tag, Filters filters) {
    return searchWithScope(
        actor,
        "",
        scope.size() == 1 ? scope.getFirst() : null,
        folder,
        tag,
        1,
        201,
        "fulltext",
        filters,
        null,
        scope,
        true);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Result retrievalKeyword(
      String actor,
      String term,
      List<Long> scope,
      Long folder,
      Long tag,
      int page,
      int size,
      Filters filters) {
    return searchWithScope(
        actor,
        term,
        scope.size() == 1 ? scope.getFirst() : null,
        folder,
        tag,
        page,
        size,
        "fulltext",
        filters,
        null,
        scope,
        false);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void verifyRetrievalPage(String actor, List<Long> scope, Map<Long, Long> versions) {
    verifyRetrievalPage(actor, scope, versions, false);
  }

  /** Called only for already authorized IDs under the enclosing search's library locks. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Map<Long, String> retrievalIndexIdentity(
      String actor, List<Long> scope, Map<Long, Long> versions) {
    verifyRetrievalPage(actor, scope, versions);
    if (versions.isEmpty()) return Map.of();
    var result = new LinkedHashMap<Long, String>();
    jdbc.query(
        "SELECT"
            + " document_id,MIN(build_id),MAX(build_id),MIN(content_revision),MAX(content_revision),COUNT(*)"
            + " FROM document_embedding_chunk WHERE document_id IN ("
            + String.join(",", Collections.nCopies(versions.size(), "?"))
            + ") GROUP BY document_id",
        (org.springframework.jdbc.core.RowCallbackHandler)
            r -> {
              result.put(
                  r.getLong(1),
                  r.getString(2)
                      + ":"
                      + r.getString(3)
                      + ":"
                      + r.getLong(4)
                      + ":"
                      + r.getLong(5)
                      + ":"
                      + r.getLong(6));
            },
        versions.keySet().toArray());
    return Map.copyOf(result);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void verifyRetrievalPage(
      String actor, List<Long> scope, Map<Long, Long> versions, boolean includeInactive) {
    long user = user(actor);
    var libraries = lockedScope(user, scope);
    if (versions.isEmpty()) return;
    var query =
        query(
            user,
            libraries,
            null,
            null,
            List.of(),
            false,
            new Filters(null, null, null, null, "relevance", includeInactive),
            clock.instant(),
            null);
    var args = scoped(libraries, query.arguments());
    args.addAll(versions.keySet());
    var current =
        jdbc.query(
            DocumentValiditySql.forLibraries(libraries.size())
                + "SELECT d.id,d.version "
                + query.where()
                + " AND d.id IN ("
                + String.join(",", Collections.nCopies(versions.size(), "?"))
                + ")",
            (r, i) -> Map.entry(r.getLong(1), r.getLong(2)),
            args.toArray());
    if (current.size() != versions.size()
        || current.stream().anyMatch(e -> !e.getValue().equals(versions.get(e.getKey()))))
      throw ApiException.conflict();
    user(actor);
  }

  private Result searchWithScope(
      String actor,
      String input,
      Long library,
      Long folder,
      Long tag,
      int page,
      int pageSize,
      String mode,
      Filters filters,
      String credentialId,
      List<Long> scope,
      boolean browse) {
    long user = user(actor);
    validate(filters);
    String term = input == null ? "" : input.strip();
    if (term.codePointCount(0, term.length()) > 256) throw new ApiException(400, "搜索词不能超过256字符");
    if (page < 1 || pageSize < 1 || pageSize > (browse ? 201 : 50))
      throw new ApiException(400, "页码需大于0，每页数量需在1至50之间");
    if (!List.of("fulltext", "exact").contains(mode)) throw new ApiException(400, "不支持的搜索模式");
    if ((library != null && library < 1)
        || (folder != null && folder < 0)
        || (tag != null && tag < 1)) throw new ApiException(400, "搜索范围标识无效");
    if (library == null && (folder != null || tag != null))
      throw new ApiException(400, "按目录或标签筛选时请先选择知识库");
    List<String> terms =
        mode.equals("exact")
            ? List.of(term)
            : TERMS.matcher(term).results().map(match -> match.group()).distinct().toList();
    String engine = engine(mode, terms);
    if (term.isEmpty() && !browse) return new Result(List.of(), 0, page, pageSize, engine);
    if (terms.isEmpty() && !browse) terms = List.of(term);
    var libraries = scope == null ? lockedLibraries(user, library) : lockedScope(user, scope);
    Instant asOf = Instant.now(clock);
    validateFilters(library, folder, tag);
    if (libraries.isEmpty()) return new Result(List.of(), 0, page, pageSize, engine);
    boolean nativeFulltext = mysql && engine.equals("mysql-ngram");
    Query query =
        query(user, libraries, folder, tag, terms, nativeFulltext, filters, asOf, credentialId);
    long total =
        jdbc.queryForObject(
            DocumentValiditySql.forLibraries(libraries.size()) + "SELECT COUNT(*) " + query.where(),
            Long.class,
            scoped(libraries, query.arguments()).toArray());
    // InnoDB can assign zero IDF to a term present in every indexed chunk. Preserve literal
    // matches with an explicitly reported fallback, using the same authorized library scope.
    if (nativeFulltext && total == 0) {
      nativeFulltext = false;
      engine = "contains-zero-score";
      query = query(user, libraries, folder, tag, terms, false, filters, asOf, credentialId);
      total =
          jdbc.queryForObject(
              DocumentValiditySql.forLibraries(libraries.size())
                  + "SELECT COUNT(*) "
                  + query.where(),
              Long.class,
              scoped(libraries, query.arguments()).toArray());
    }
    String rank =
        nativeFulltext
            ? "COALESCE((SELECT MAX(MATCH(s.search_text) AGAINST (? IN BOOLEAN MODE)) FROM"
                + " document_search_chunk s WHERE s.document_id=d.id),0)"
            : "1.0";
    List<Object> arguments = new ArrayList<>(libraries);
    for (int index = 0; index < 4; index++)
      arguments.add(LocalDateTime.ofInstant(asOf, ZoneOffset.UTC));
    if (nativeFulltext) arguments.add(booleanAny(terms));
    arguments.addAll(query.arguments());
    arguments.add(pageSize);
    arguments.add((long) (page - 1) * pageSize);
    var candidates =
        jdbc.query(
            DocumentValiditySql.forLibraries(libraries.size())
                + "SELECT"
                + " d.id,d.library_id,d.author_id,d.title,d.filename,d.status,d.version,d.byte_size,d.parse_state,COALESCE(dm.updated_at,d.created_at)"
                + " AS updated_at,u.display_name,"
                + FILE_TYPE_SQL
                + " AS file_type,CASE WHEN dm.effective_from>? THEN 'NOT_YET_EFFECTIVE'"
                + " WHEN dm.expires_at<=? THEN 'EXPIRED' WHEN "
                + DocumentValiditySql.superseded("d", "?")
                + " THEN 'SUPERSEDED' ELSE 'ACTIVE' END AS validity_state,"
                + rank
                + " AS score, (SELECT f.name FROM library_folder f WHERE f.id=d.folder_id"
                + " AND f.library_id=d.library_id) AS folder_name "
                + query.where()
                + order(filters.sort())
                + " LIMIT ? OFFSET ?",
            (row, index) ->
                new Candidate(
                    row.getLong("id"),
                    row.getLong("library_id"),
                    row.getLong("author_id"),
                    row.getString("title"),
                    row.getString("filename"),
                    row.getString("status"),
                    row.getLong("version"),
                    row.getLong("byte_size"),
                    row.getString("parse_state"),
                    row.getDouble("score"),
                    row.getTimestamp("updated_at").toInstant(),
                    row.getString("display_name"),
                    row.getString("file_type"),
                    row.getString("validity_state"),
                    row.getString("folder_name")),
            arguments.toArray());
    var snippets = terms.isEmpty() ? Map.<Long, Snippet>of() : snippets(candidates, query);
    requireReadablePage(candidates, user(actor));
    List<Item> items = new ArrayList<>();
    for (var candidate : candidates) {
      var snippet = snippets.getOrDefault(candidate.id(), new Snippet("", false));
      items.add(
          new Item(
              candidate.id(),
              candidate.libraryId(),
              candidate.authorId(),
              candidate.title(),
              candidate.filename(),
              candidate.status(),
              candidate.version(),
              candidate.byteSize(),
              candidate.parseState(),
              snippet.text(),
              candidate.score(),
              candidate.updatedAt(),
              candidate.authorName(),
              candidate.fileType(),
              candidate.validityState(),
              candidate.folderName(),
              snippet.bodyMatch()));
    }
    user(actor);
    return new Result(items, total, page, pageSize, engine);
  }

  record VectorChunk(
      long documentId,
      long libraryId,
      long version,
      String title,
      int segment,
      int start,
      int end,
      byte[] vector) {}

  boolean eligibleForEmbedding(String actor, long library, long document) {
    long user = user(actor);
    var scope =
        query(
            user,
            List.of(library),
            null,
            null,
            List.of(),
            false,
            Filters.defaults(),
            Instant.now(clock),
            null);
    var arguments = scoped(List.of(library), scope.arguments());
    arguments.add(document);
    return jdbc.queryForObject(
            DocumentValiditySql.forLibraries(1)
                + "SELECT COUNT(*) "
                + scope.where()
                + " AND d.id=? "
                + EMBEDDING_PROVENANCE,
            Long.class,
            arguments.toArray())
        == 1;
  }

  List<VectorChunk> embeddingChunks(String actor, List<Long> libraries, int limit) {
    long user = user(actor);
    var scope =
        query(
            user,
            libraries,
            null,
            null,
            List.of(),
            false,
            Filters.defaults(),
            Instant.now(clock),
            null);
    var arguments = scoped(libraries, scope.arguments());
    arguments.add(limit);
    return jdbc.query(
        DocumentValiditySql.forLibraries(libraries.size())
            + """
            SELECT d.id,d.library_id,d.version,d.title,e.segment_index,e.start_offset,e.end_offset,e.embedding
            FROM document_embedding_chunk e JOIN (
              SELECT d.id,d.library_id,d.version,d.title,d.content_revision
            """
            + scope.where()
            + EMBEDDING_PROVENANCE
            + """
            ) d ON d.id=e.document_id AND d.content_revision=e.content_revision
            ORDER BY e.document_id,e.chunk_number LIMIT ?
            """,
        (row, index) ->
            new VectorChunk(
                row.getLong(1),
                row.getLong(2),
                row.getLong(3),
                row.getString(4),
                row.getInt(5),
                row.getInt(6),
                row.getInt(7),
                row.getBytes(8)),
        arguments.toArray());
  }

  private static final String EMBEDDING_PROVENANCE =
      """
      AND NOT EXISTS (
        SELECT 1 FROM document_provenance_library p
        WHERE p.document_id=d.id AND p.source_library_id<>d.library_id
      )
      """;

  private List<Long> lockedLibraries(long user, Long library) {
    if (library != null && library < 1) throw new ApiException(400, "搜索范围标识无效");
    var libraries = content.accessibleLibraryIds(user, library);
    if (library != null && libraries.isEmpty()) throw ApiException.hidden();
    for (long id : libraries) content.lock(id);
    if (library != null) content.role(library, user);
    return libraries;
  }

  private List<Long> lockedScope(long user, List<Long> selected) {
    if (selected.size() > 100
        || selected.stream().anyMatch(id -> id == null || id < 1)
        || selected.stream().distinct().count() != selected.size())
      throw new ApiException(400, "请选择有效的知识库范围，最多 100 个");
    if (selected.isEmpty()) return List.of();
    var ordered = selected.stream().sorted().toList();
    if (!content.accessibleLibraryIds(user, null).containsAll(ordered)) throw ApiException.hidden();
    for (long id : ordered) {
      content.lock(id);
      content.role(id, user);
    }
    return ordered;
  }

  public enum PermissionObservation {
    LIBRARY_HIDDEN,
    TARGET_PRESENT,
    TARGET_ABSENT
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public PermissionObservation observePermission(
      String actor, String term, long library, Long target) {
    Result result;
    try {
      result = search(actor, term, library, null, null, 1, 10, "fulltext");
    } catch (ApiException failure) {
      if (failure.status == 404) return PermissionObservation.LIBRARY_HIDDEN;
      throw failure;
    }
    return target != null && result.items().stream().anyMatch(item -> item.id() == target)
        ? PermissionObservation.TARGET_PRESENT
        : PermissionObservation.TARGET_ABSENT;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<Author> authors(String actor, Long library, boolean includeInactive) {
    long user = user(actor);
    var libraries = lockedLibraries(user, library);
    return authorsForScope(actor, user, libraries, includeInactive);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<Author> authorsSelected(String actor, List<Long> selected, boolean includeInactive) {
    long user = user(actor);
    var libraries = lockedScope(user, selected);
    return authorsForScope(actor, user, libraries, includeInactive);
  }

  private List<Author> authorsForScope(
      String actor, long user, List<Long> libraries, boolean includeInactive) {
    if (libraries.isEmpty()) return List.of();
    var filters = new Filters(null, null, null, null, "relevance", includeInactive);
    var scope =
        query(user, libraries, null, null, List.of(), false, filters, Instant.now(clock), null);
    var authors =
        jdbc.query(
            DocumentValiditySql.forLibraries(libraries.size())
                + "SELECT DISTINCT u.id,u.display_name "
                + scope.where()
                + " ORDER BY u.display_name,u.id LIMIT 200",
            (row, index) -> new Author(row.getLong(1), row.getString(2)),
            scoped(libraries, scope.arguments()).toArray());
    user(actor);
    return authors;
  }

  private void validate(Filters filters) {
    if (filters == null
        || !List.of("relevance", "updated-desc", "updated-asc").contains(filters.sort()))
      throw new ApiException(400, "不支持的排序方式");
    if (filters.fileType() != null && !FILE_TYPES.contains(filters.fileType()))
      throw new ApiException(400, "不支持的文件类型");
    if (filters.authorId() != null && filters.authorId() < 1)
      throw new ApiException(400, "上传人标识无效");
    for (Instant date : new Instant[] {filters.updatedFrom(), filters.updatedBefore()}) {
      if (date != null
          && (date.isBefore(Instant.parse("1000-01-01T00:00:00Z"))
              || date.isAfter(Instant.parse("9999-12-31T23:59:59Z"))))
        throw new ApiException(400, "更新时间超出支持范围");
    }
    if (filters.updatedFrom() != null
        && filters.updatedBefore() != null
        && !filters.updatedFrom().isBefore(filters.updatedBefore()))
      throw new ApiException(400, "更新时间起点必须早于终点");
  }

  private String order(String sort) {
    return switch (sort) {
      case "updated-desc" -> " ORDER BY COALESCE(dm.updated_at,d.created_at) DESC,d.id DESC";
      case "updated-asc" -> " ORDER BY COALESCE(dm.updated_at,d.created_at) ASC,d.id DESC";
      default -> " ORDER BY score DESC,d.id DESC";
    };
  }

  private List<Object> scoped(List<Long> libraries, List<Object> arguments) {
    var result = new ArrayList<Object>(libraries);
    result.addAll(arguments);
    return result;
  }

  private String engine(String mode, List<String> terms) {
    if (mode.equals("exact")) return "contains-explicit";
    if (terms.isEmpty()) return "contains-symbol-query";
    if (terms.stream().anyMatch(term -> term.codePointCount(0, term.length()) < tokenSize))
      return "contains-short-query";
    return databaseEngine();
  }

  private void validateFilters(Long library, Long folder, Long tag) {
    if (folder != null
        && folder != 0
        && jdbc.queryForObject(
                "SELECT COUNT(*) FROM library_folder WHERE id=? AND library_id=?",
                Long.class,
                folder,
                library)
            != 1) throw new ApiException(400, "目录不属于所选知识库");
    if (tag != null
        && jdbc.queryForObject(
                "SELECT COUNT(*) FROM library_tag WHERE id=? AND library_id=?",
                Long.class,
                tag,
                library)
            != 1) throw new ApiException(400, "标签不属于所选知识库");
  }

  private Query query(
      long user,
      List<Long> libraries,
      Long folder,
      Long tag,
      List<String> terms,
      boolean nativeFulltext,
      Filters filters,
      Instant asOf,
      String credentialId) {
    StringBuilder where =
        new StringBuilder(
            """
            FROM knowledge_document d JOIN knowledge_library l ON l.id=d.library_id
            JOIN
            """
                + LibraryMembershipSql.FOR_USER
                + """
                 m ON m.library_id=l.id
                JOIN app_user u ON u.id=d.author_id
                LEFT JOIN document_metadata dm ON dm.document_id=d.id
                WHERE l.state<>'DELETED' AND d.deleted_at IS NULL AND d.status='PUBLISHED' AND d.parse_state='READY'
                """);
    List<Object> arguments = new ArrayList<>();
    arguments.add(user);
    arguments.add(user);
    where.append(" AND ").append(DocumentAccessSql.allowed("d", "m.user_id"));
    if (credentialId != null) {
      where.append(" AND ").append(DocumentProvenanceSql.withinCredential("d"));
      arguments.add(credentialId);
    }
    where
        .append(" AND l.id IN (")
        .append(String.join(",", Collections.nCopies(libraries.size(), "?")))
        .append(")");
    arguments.addAll(libraries);
    if (!filters.includeInactive()) {
      where.append(" AND ").append(DocumentValiditySql.active("d", "dm", "?"));
      for (int index = 0; index < 4; index++)
        arguments.add(LocalDateTime.ofInstant(asOf, ZoneOffset.UTC));
    }
    if (filters.fileType() != null) {
      where.append(" AND (").append(FILE_TYPE_SQL).append(")=?");
      arguments.add(filters.fileType());
    }
    if (filters.authorId() != null) {
      where.append(" AND d.author_id=?");
      arguments.add(filters.authorId());
    }
    if (filters.updatedFrom() != null) {
      where.append(" AND COALESCE(dm.updated_at,d.created_at)>=?");
      arguments.add(Timestamp.from(filters.updatedFrom()));
    }
    if (filters.updatedBefore() != null) {
      where.append(" AND COALESCE(dm.updated_at,d.created_at)<?");
      arguments.add(Timestamp.from(filters.updatedBefore()));
    }
    if (folder != null) {
      where.append(folder == 0 ? " AND d.folder_id IS NULL" : " AND d.folder_id=?");
      if (folder != 0) arguments.add(folder);
    }
    if (tag != null) {
      where.append(
          " AND EXISTS(SELECT 1 FROM document_tag t WHERE t.document_id=d.id AND t.tag_id=?)");
      arguments.add(tag);
    }
    for (String term : terms) {
      where.append(
          " AND EXISTS(SELECT 1 FROM document_search_chunk c WHERE c.document_id=d.id AND ");
      where.append(
          nativeFulltext
              ? "(MATCH(c.search_text) AGAINST (? IN BOOLEAN MODE)>0 OR"
                  + " LOCATE(LOWER(?),LOWER(c.search_text))>0))"
              : "LOCATE(LOWER(?),LOWER(c.search_text))>0)");
      arguments.add(nativeFulltext ? "+\"" + term + "\"" : term);
      // A zero relevance score must not hide a committed literal match, including when
      // only some chunks receive zero scores after a burst of publications.
      if (nativeFulltext) arguments.add(term);
    }
    return new Query(where.toString(), arguments, terms, nativeFulltext);
  }

  private String booleanAny(List<String> terms) {
    return terms.stream()
        .map(term -> "\"" + term + "\"")
        .collect(java.util.stream.Collectors.joining(" "));
  }

  private void requireReadablePage(List<Candidate> candidates, long user) {
    if (candidates.isEmpty()) return;
    List<Object> arguments = new ArrayList<>();
    arguments.add(user);
    arguments.add(user);
    candidates.forEach(candidate -> arguments.add(candidate.id()));
    long readable =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_document d JOIN knowledge_library l ON"
                + " l.id=d.library_id JOIN "
                + LibraryMembershipSql.FOR_USER
                + " m ON m.library_id=l.id"
                + " WHERE l.state<>'DELETED' AND d.deleted_at IS NULL AND d.status='PUBLISHED' AND"
                + " d.parse_state='READY' AND d.id IN ("
                + String.join(",", Collections.nCopies(candidates.size(), "?"))
                + ") AND "
                + DocumentAccessSql.allowed("d", "m.user_id"),
            Long.class,
            arguments.toArray());
    if (readable != candidates.size()) throw ApiException.hidden();
  }

  private Map<Long, Snippet> snippets(List<Candidate> candidates, Query query) {
    if (candidates.isEmpty()) return Map.of();
    List<Object> arguments = new ArrayList<>();
    String rank = query.nativeFulltext() ? "MATCH(search_text) AGAINST (? IN BOOLEAN MODE)" : "1.0";
    if (query.nativeFulltext()) arguments.add(booleanAny(query.terms()));
    candidates.forEach(candidate -> arguments.add(candidate.id()));
    StringBuilder condition = new StringBuilder();
    if (query.nativeFulltext()) {
      condition.append("MATCH(search_text) AGAINST (? IN BOOLEAN MODE)>0");
      arguments.add(booleanAny(query.terms()));
      for (String term : query.terms()) {
        condition.append(" OR LOCATE(LOWER(?),LOWER(search_text))>0");
        arguments.add(term);
      }
    } else {
      for (String term : query.terms()) {
        if (!condition.isEmpty()) condition.append(" OR ");
        condition.append("LOCATE(LOWER(?),LOWER(search_text))>0");
        arguments.add(term);
      }
    }
    // Rank only identifiers, not full chunk bodies, in the window's temporary result.
    // Read the selected body after Top1 and restrict every match to authorized page IDs.
    var parts =
        jdbc.query(
            "SELECT chosen.document_id,c.search_text,chosen.chunk_number FROM (SELECT"
                + " document_id,chunk_number,ROW_NUMBER() OVER (PARTITION BY document_id ORDER BY"
                + " CASE WHEN chunk_number=0 THEN 0 ELSE 1 END DESC,"
                + rank
                + " DESC,chunk_number) AS snippet_rank FROM document_search_chunk WHERE document_id"
                + " IN ("
                + String.join(",", Collections.nCopies(candidates.size(), "?"))
                + ") AND ("
                + condition
                + ")) chosen JOIN document_search_chunk c ON c.document_id=chosen.document_id"
                + " AND c.chunk_number=chosen.chunk_number WHERE chosen.snippet_rank=1",
            (row, index) ->
                Map.entry(
                    row.getLong(1),
                    new Snippet(snippet(row.getString(2), query.terms()), row.getInt(3) != 0)),
            arguments.toArray());
    Map<Long, Snippet> snippets = new HashMap<>();
    for (var part : parts) snippets.put(part.getKey(), part.getValue());
    return snippets;
  }

  private String snippet(String text, List<String> terms) {
    int found = 0, matchEnd = 0;
    for (String term : terms) {
      var match =
          Pattern.compile(Pattern.quote(term), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
              .matcher(text);
      if (match.find()) {
        found = match.start();
        matchEnd = match.end();
        break;
      }
    }
    // Match in the original text: lowercasing (for example U+0130) can change UTF-16 length.
    int preceding = text.codePointCount(0, found);
    int start = text.offsetByCodePoints(found, -Math.min(60, preceding));
    int remaining = text.codePointCount(start, text.length());
    // Keep a complete accepted 256-code-point literal, including ellipses. Normal snippets
    // stay within 240; a long literal needs at most 318 code points including left context.
    int required =
        text.codePointCount(start, matchEnd)
            + (start > 0 ? 1 : 0)
            + (matchEnd < text.length() ? 1 : 0);
    int budget = Math.max(240, required) - (start > 0 ? 1 : 0);
    int count = Math.min(budget, remaining);
    if (count < remaining) count--;
    int end = text.offsetByCodePoints(start, count);
    return (start > 0 ? "…" : "") + text.substring(start, end) + (end < text.length() ? "…" : "");
  }
}
