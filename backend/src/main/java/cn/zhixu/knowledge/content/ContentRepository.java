package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.common.ApiException;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class ContentRepository {
  public record Library(
      long id,
      String name,
      String description,
      long ownerId,
      long version,
      String memberRole,
      String state,
      long quotaBytes,
      long usedBytes,
      boolean canDownload,
      long reservedBytes,
      int documentLimit,
      List<String> permissions,
      String publishMode,
      String libraryType,
      Long departmentId,
      String departmentName,
      String visibility) {}

  public record Capacity(
      long quotaBytes,
      long usedBytes,
      long reservedBytes,
      long availableBytes,
      int documentLimit,
      long usedDocuments,
      long reservedDocuments,
      Long availableDocuments) {}

  private static final String USED_DOCUMENTS =
      """
      (SELECT COUNT(*) FROM knowledge_document d WHERE d.library_id=l.id
        AND NOT EXISTS (SELECT 1 FROM document_purge p WHERE p.document_id=d.id))
      """;
  private static final String RESERVED_DOCUMENTS =
      "(SELECT COUNT(*) FROM upload_session s WHERE s.library_id=l.id AND s.state='OPEN')";

  public record Member(
      long userId,
      String username,
      String displayName,
      String memberRole,
      boolean enabled,
      boolean canDownload,
      List<String> permissions) {}

  public record Candidate(long userId, String username, String displayName) {}

  public record Document(
      long id,
      long libraryId,
      long authorId,
      String title,
      String filename,
      String content,
      String status,
      long version,
      long byteSize,
      String sha256,
      boolean restricted,
      Instant deletedAt,
      String parseState,
      String mediaType,
      String locationsJson,
      String warningsJson,
      @com.fasterxml.jackson.annotation.JsonIgnore String objectKey,
      long contentRevision,
      boolean noteSubmission) {}

  public record Summary(
      long id,
      long libraryId,
      long authorId,
      String title,
      String filename,
      String status,
      long version,
      long byteSize,
      String parseState) {}

  static final String ACL = DocumentAccessSql.allowed("d", "m.user_id");
  static final String VISIBLE =
      """
      l.state<>'DELETED' AND d.deleted_at IS NULL AND NOT EXISTS(SELECT 1 FROM document_purge p WHERE p.document_id=d.id)
      AND (d.status='PUBLISHED' OR d.author_id=m.user_id OR m.can_review=TRUE OR m.can_manage=TRUE)
      AND
      """
          + ACL;
  private final JdbcTemplate jdbc;
  private final TextPayloadRepository payloads;

  private static final String LIBRARY_SCOPE_FIELDS =
      """
      d.name AS department_name, CASE
        WHEN l.library_type='PERSONAL' THEN 'OWNER_ONLY'
        WHEN l.enterprise_visible=TRUE THEN 'ENTERPRISE_MEMBERS'
        WHEN l.library_type='DEPARTMENT' AND EXISTS (
          SELECT 1 FROM library_department_grant g
          WHERE g.library_id=l.id AND g.department_id=l.department_id
        ) THEN 'DEPARTMENT_MEMBERS'
        ELSE 'EXPLICIT_MEMBERS'
      END AS library_visibility
      """;

  public ContentRepository(JdbcTemplate jdbc, TextPayloadRepository payloads) {
    this.jdbc = jdbc;
    this.payloads = payloads;
  }

  public List<Library> libraries(long user) {
    return jdbc.query(
        "SELECT"
            + " l.*,m.member_role,m.can_download,m.can_edit,m.can_review,m.can_publish,m.can_manage,"
            + LIBRARY_SCOPE_FIELDS
            + " FROM knowledge_library l LEFT JOIN department d ON d.id=l.department_id JOIN "
            + LibraryMembershipSql.FOR_USER
            + """
             m ON m.library_id=l.id
            WHERE l.state<>'DELETED' ORDER BY l.id DESC LIMIT 200
            """,
        (row, index) ->
            library(
                row,
                row.getString("member_role"),
                row.getBoolean("can_download"),
                permissions(row)),
        user,
        user);
  }

  private static Library library(
      java.sql.ResultSet row, String role, boolean download, List<String> permissions)
      throws java.sql.SQLException {
    return new Library(
        row.getLong("id"),
        row.getString("name"),
        row.getString("description"),
        row.getLong("owner_id"),
        row.getLong("version"),
        role,
        row.getString("state"),
        row.getLong("quota_bytes"),
        row.getLong("used_bytes"),
        download,
        row.getLong("reserved_bytes"),
        row.getInt("document_limit"),
        permissions,
        row.getString("publish_mode"),
        row.getString("library_type"),
        row.getObject("department_id", Long.class),
        row.getString("department_name"),
        row.getString("library_visibility"));
  }

  public List<Long> accessibleLibraryIds(long user, Long library) {
    return jdbc.query(
        "SELECT m.library_id FROM "
            + LibraryMembershipSql.FOR_USER
            + " m JOIN knowledge_library l ON l.id=m.library_id"
            + " WHERE l.state<>'DELETED' AND (? IS NULL OR l.id=?) ORDER BY l.id",
        (row, index) -> row.getLong(1),
        user,
        user,
        library,
        library);
  }

  public boolean sourcesWithinLibraries(long document, List<Long> libraries) {
    if (libraries.isEmpty()) return false;
    String markers = String.join(",", java.util.Collections.nCopies(libraries.size(), "?"));
    var args = new java.util.ArrayList<Object>();
    args.add(document);
    args.addAll(libraries);
    args.add(document);
    args.addAll(libraries);
    return jdbc.queryForObject(
            """
            SELECT CASE WHEN EXISTS(SELECT 1 FROM document_provenance_source
                WHERE document_id=? AND source_library_id NOT IN (%s))
              OR EXISTS(SELECT 1 FROM document_provenance_library
                WHERE document_id=? AND source_library_id NOT IN (%s)) THEN 0 ELSE 1 END
            """
                .formatted(markers, markers),
            Integer.class,
            args.toArray())
        == 1;
  }

  public boolean canDownload(long library, long user) {
    return jdbc
        .query(
            "SELECT m.can_download FROM "
                + LibraryMembershipSql.FOR_USER
                + " m WHERE m.library_id=?",
            (row, index) -> row.getBoolean(1),
            user,
            user,
            library)
        .stream()
        .findFirst()
        .orElse(false);
  }

  public List<String> permissions(long library, long user) {
    var rows =
        jdbc.query(
            "SELECT m.* FROM "
                + LibraryMembershipSql.FOR_USER
                + " m JOIN knowledge_library l ON l.id=m.library_id WHERE m.library_id=? AND"
                + " l.state<>'DELETED'",
            (row, index) -> permissions(row),
            user,
            user,
            library);
    if (rows.isEmpty()) throw ApiException.hidden();
    return rows.getFirst();
  }

  private static List<String> permissions(java.sql.ResultSet row) throws java.sql.SQLException {
    var result = new java.util.ArrayList<String>();
    result.add("READ");
    for (String key : List.of("EDIT", "REVIEW", "PUBLISH", "DOWNLOAD", "MANAGE"))
      if (row.getBoolean("can_" + key.toLowerCase(java.util.Locale.ROOT))) result.add(key);
    return List.copyOf(result);
  }

  public boolean has(long library, long user, String permission) {
    if ("MANAGE".equals(permission)) return canManage(library, user);
    return permissions(library, user).contains(permission);
  }

  public boolean canManage(long library, long user) {
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM app_user u JOIN knowledge_library l ON l.id=?"
                + " WHERE u.id=? AND u.enabled=TRUE AND u.must_change_password=FALSE"
                + " AND (l.library_type<>'PERSONAL' OR l.owner_id=u.id)"
                + " AND (u.system_role='ADMIN' OR EXISTS (SELECT 1"
                + " FROM library_member m WHERE m.library_id=l.id AND m.user_id=u.id AND"
                + " (m.member_role='OWNER' OR COALESCE(m.can_manage,FALSE))))",
            Long.class,
            library,
            user)
        == 1;
  }

  public void requireManage(long library, long user) {
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_library WHERE id=? AND state<>'DELETED'"
                + " AND (library_type<>'PERSONAL' OR owner_id=?)",
            Long.class,
            library,
            user)
        != 1) throw ApiException.hidden();
    if (!canManage(library, user)) throw ApiException.forbidden();
  }

  public boolean directPublish(Document document, long user) {
    long library = document.libraryId();
    return !document.noteSubmission()
        && has(library, user, "EDIT")
        && has(library, user, "PUBLISH")
        && "DIRECT_PUBLISH"
            .equals(
                jdbc.queryForObject(
                    "SELECT publish_mode FROM knowledge_library WHERE id=?",
                    String.class,
                    library));
  }

  public List<Library> manageable(long user) {
    boolean admin =
        jdbc.queryForObject(
                "SELECT COUNT(*) FROM app_user WHERE id=? AND system_role='ADMIN' AND enabled=TRUE"
                    + " AND must_change_password=FALSE",
                Long.class,
                user)
            == 1;
    if (!admin)
      return libraries(user).stream().filter(l -> l.permissions().contains("MANAGE")).toList();
    var mine =
        libraries(user).stream().collect(java.util.stream.Collectors.toMap(Library::id, l -> l));
    return jdbc.query(
        "SELECT l.*, "
            + LIBRARY_SCOPE_FIELDS
            + " FROM knowledge_library l LEFT JOIN department d ON d.id=l.department_id"
            + " WHERE l.state<>'DELETED' AND (l.library_type<>'PERSONAL' OR l.owner_id=?)"
            + " ORDER BY l.id DESC LIMIT 200",
        (r, i) -> {
          var existing = mine.get(r.getLong("id"));
          if (existing != null)
            return library(
                r,
                existing.memberRole(),
                existing.canDownload(),
                java.util.stream.Stream.concat(
                        existing.permissions().stream(), java.util.stream.Stream.of("MANAGE"))
                    .distinct()
                    .toList());
          return library(r, "MANAGER", false, List.of("MANAGE"));
        },
        user);
  }

  public String role(long library, long user) {
    var roles =
        jdbc.query(
            "SELECT m.member_role FROM "
                + LibraryMembershipSql.FOR_USER
                + " m JOIN knowledge_library l ON l.id=m.library_id"
                + " WHERE m.library_id=? AND l.state<>'DELETED'",
            (row, index) -> row.getString(1),
            user,
            user,
            library);
    if (roles.isEmpty()) throw ApiException.hidden();
    return roles.getFirst();
  }

  public void lock(long library) {
    if (jdbc.query(
            "SELECT id FROM knowledge_library WHERE id=? FOR UPDATE",
            (row, index) -> row.getLong(1),
            library)
        .isEmpty()) throw ApiException.hidden();
  }

  public void requireWritable(long library) {
    String state =
        jdbc.queryForObject(
            "SELECT state FROM knowledge_library WHERE id=?", String.class, library);
    if (!"ACTIVE".equals(state)) throw new ApiException(409, "知识库当前为只读状态，请先恢复为活动状态");
  }

  /** Governance of recycled content retains the same membership, ACL and provenance boundary. */
  public void requireGovernanceRead(long document, long user) {
    var current = metadata(document);
    if (!canManage(current.libraryId(), user)) throw ApiException.hidden();
    permissions(current.libraryId(), user);
    if (current.deletedAt() == null) {
      requireReadable(document, user);
      return;
    }
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_document d JOIN app_user u ON u.id=? WHERE d.id=? AND"
                + " u.enabled=TRUE AND u.must_change_password=FALSE AND "
                + DocumentAccessSql.allowed("d", "u.id"),
            Integer.class,
            user,
            document)
        != 1) throw ApiException.hidden();
  }

  public void requireReadable(long document, long user) {
    Long count =
        jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM knowledge_document d JOIN knowledge_library l ON l.id=d.library_id
            JOIN
            """
                + LibraryMembershipSql.FOR_USER
                + " m ON m.library_id=l.id WHERE d.id=? AND "
                + VISIBLE,
            Long.class,
            user,
            user,
            document);
    if (count == null || count == 0) throw ApiException.hidden();
  }

  public List<Long> departmentIds() {
    return jdbc.queryForList("SELECT id FROM department ORDER BY code,id", Long.class);
  }

  public boolean departmentExists(long department) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM department WHERE id=?", Long.class, department)
        == 1;
  }

  public void lockOrganization() {
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
  }

  public long createLibrary(
      String name,
      String description,
      long owner,
      String type,
      Long department,
      boolean enterpriseVisible) {
    long id =
        insert(
            "INSERT INTO"
                + " knowledge_library(name,description,owner_id,library_type,publish_mode,department_id,enterprise_visible)"
                + " VALUES (?,?,?,?,?,?,?)",
            name,
            description,
            owner,
            type,
            "PERSONAL".equals(type) ? "DIRECT_PUBLISH" : "INDEPENDENT_REVIEW",
            department,
            enterpriseVisible);
    jdbc.update(
        "INSERT INTO library_member(library_id,user_id,member_role,can_download) VALUES"
            + " (?,?,'OWNER',TRUE)",
        id,
        owner);
    if (department != null) insertDepartmentGrant(id, department, "READER", false);
    return id;
  }

  public void insertDepartmentGrant(
      long library, long department, String role, boolean canDownload) {
    insertDepartmentGrant(library, department, role, canDownload, false);
  }

  public void insertDepartmentGrant(
      long library, long department, String role, boolean canDownload, boolean includeDescendants) {
    jdbc.update(
        "INSERT INTO"
            + " library_department_grant(library_id,department_id,member_role,can_download,include_descendants)"
            + " VALUES (?,?,?,?,?)",
        library,
        department,
        role,
        canDownload,
        includeDescendants);
  }

  private boolean personalLibrary(long library) {
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_library WHERE id=? AND library_type='PERSONAL'",
            Long.class,
            library)
        == 1;
  }

  public void requireShareableLibrary(long library) {
    if (personalLibrary(library)) throw new ApiException(403, "个人知识库仅限本人，无法创建共享授权");
  }

  public void requireReviewableLibrary(long library) {
    if (personalLibrary(library)) throw new ApiException(409, "个人知识库资料可在库内直接发布");
  }

  public List<Member> members(long library) {
    return jdbc.query(
        """
        SELECT u.id,u.username,u.display_name,u.enabled,m.member_role,m.can_download,
          (m.member_role='OWNER' OR COALESCE(m.can_edit,m.member_role IN ('EDITOR','REVIEWER'))) AS can_edit,
          (m.member_role='OWNER' OR COALESCE(m.can_review,m.member_role='REVIEWER')) AS can_review,
          (m.member_role='OWNER' OR COALESCE(m.can_publish,FALSE)) AS can_publish,
          (m.member_role='OWNER' OR COALESCE(m.can_manage,FALSE)) AS can_manage
        FROM app_user u JOIN library_member m ON m.user_id=u.id WHERE m.library_id=? ORDER BY u.id LIMIT 200
        """,
        (row, index) ->
            new Member(
                row.getLong(1),
                row.getString(2),
                row.getString(3),
                row.getString(5),
                row.getBoolean(4),
                row.getBoolean(6),
                permissions(row)),
        library);
  }

  public List<Candidate> candidates(String query) {
    return jdbc.query(
        "SELECT id,username,display_name FROM app_user WHERE enabled=TRUE AND (LOCATE(?,username)>0"
            + " OR LOCATE(?,display_name)>0) ORDER BY username LIMIT 20",
        (row, index) -> new Candidate(row.getLong(1), row.getString(2), row.getString(3)),
        query,
        query);
  }

  public void setMember(long library, long user, String role, Boolean canDownload) {
    requireShareableLibrary(library);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM app_user WHERE id=? AND enabled=TRUE", Long.class, user)
        != 1) {
      throw new ApiException(400, "目标用户不存在或已停用");
    }
    var existing =
        jdbc.query(
            "SELECT member_role FROM library_member WHERE library_id=? AND user_id=?",
            (row, index) -> row.getString(1),
            library,
            user);
    if (!existing.isEmpty() && existing.getFirst().equals("OWNER")) {
      throw new ApiException(400, "请通过负责人交接调整知识库负责人");
    }
    if (existing.isEmpty()) {
      jdbc.update(
          "INSERT INTO library_member(library_id,user_id,member_role,can_download) VALUES"
              + " (?,?,?,?)",
          library,
          user,
          role,
          Boolean.TRUE.equals(canDownload));
    } else {
      jdbc.update(
          "UPDATE library_member SET"
              + " member_role=?,can_download=COALESCE(?,can_download),can_edit=NULL,can_review=NULL,can_publish=NULL,can_manage=NULL"
              + " WHERE library_id=? AND user_id=?",
          role,
          canDownload,
          library,
          user);
    }
  }

  public void removeMember(long library, long user) {
    if (jdbc.update(
            "DELETE FROM library_member WHERE library_id=? AND user_id=? AND member_role<>'OWNER'",
            library,
            user)
        != 1) {
      throw new ApiException(400, "成员不存在或为知识库负责人");
    }
    jdbc.update(
        "DELETE FROM document_acl WHERE user_id=? AND document_id IN (SELECT id FROM"
            + " knowledge_document WHERE library_id=?)",
        user,
        library);
  }

  public List<Summary> documents(long library, long user) {
    return documents(library, user, null, null);
  }

  public List<Summary> documentsPage(
      long library, long user, Long before, int size, String credentialId) {
    return summaries(
        "SELECT"
            + " d.id,d.library_id,d.author_id,d.title,d.filename,d.status,d.version,d.byte_size,d.parse_state"
            + " FROM knowledge_document d JOIN knowledge_library l ON l.id=d.library_id JOIN"
            + LibraryMembershipSql.FOR_USER
            + " m ON m.library_id=l.id WHERE d.library_id=? AND "
            + VISIBLE
            + " AND "
            + DocumentProvenanceSql.withinCredential("d")
            + " AND (? IS NULL OR d.id<?) ORDER BY d.id DESC LIMIT ?",
        user,
        user,
        library,
        credentialId,
        before,
        before,
        size);
  }

  public List<Summary> documents(long library, long user, Long folder, Long tag) {
    return summaries(
        """
        SELECT d.id,d.library_id,d.author_id,d.title,d.filename,d.status,d.version,d.byte_size,d.parse_state
        FROM knowledge_document d JOIN knowledge_library l ON l.id=d.library_id
        JOIN
        """
            + LibraryMembershipSql.FOR_USER
            + " m ON m.library_id=l.id WHERE d.library_id=? AND "
            + VISIBLE
            + " AND (? IS NULL OR (?=0 AND d.folder_id IS NULL) OR d.folder_id=?) AND (? IS NULL OR"
            + " EXISTS(SELECT 1 FROM document_tag dt WHERE dt.document_id=d.id AND dt.tag_id=?))"
            + " ORDER BY d.id DESC LIMIT 100",
        user,
        user,
        library,
        folder,
        folder,
        folder,
        tag,
        tag);
  }

  public List<Summary> search(long user, String term) {
    return summaries(
        """
        SELECT d.id,d.library_id,d.author_id,d.title,d.filename,d.status,d.version,d.byte_size,d.parse_state
        FROM knowledge_document d JOIN knowledge_library l ON l.id=d.library_id
        JOIN
        """
            + LibraryMembershipSql.FOR_USER
            + """
             m ON m.library_id=l.id
            WHERE (LOCATE(?,d.title)>0 OR LOCATE(?,d.content)>0 OR EXISTS(SELECT 1 FROM document_text_chunk c WHERE c.document_id=d.id AND c.content_kind='BODY' AND LOCATE(?,c.search_text)>0)) AND d.status='PUBLISHED' AND d.parse_state='READY' AND
            """
            + VISIBLE
            + " ORDER BY d.id DESC LIMIT 100",
        user,
        user,
        term,
        term,
        term);
  }

  private List<Summary> summaries(String sql, Object... arguments) {
    return jdbc.query(
        sql,
        (row, index) ->
            new Summary(
                row.getLong(1),
                row.getLong(2),
                row.getLong(3),
                row.getString(4),
                row.getString(5),
                row.getString(6),
                row.getLong(7),
                row.getLong(8),
                row.getString(9)),
        arguments);
  }

  public Document document(long id) {
    return load(id, true);
  }

  public Document metadata(long id) {
    return load(id, false);
  }

  private Document load(long id, boolean includeBody) {
    var documents =
        jdbc.query(
            """
            SELECT id,library_id,author_id,title,filename,%s AS content,status,version,byte_size,sha256,restricted,deleted_at,
                parse_state,media_type,%s AS locations_json,%s AS warnings_json,object_key,content_revision,
                EXISTS(SELECT 1 FROM note_library_submission s WHERE s.document_id=d.id) AS note_submission
            FROM knowledge_document d WHERE id=?
            """
                .formatted(
                    includeBody ? "content" : "''",
                    includeBody ? "locations_json" : "NULL",
                    includeBody ? "warnings_json" : "NULL"),
            (row, index) ->
                new Document(
                    row.getLong(1),
                    row.getLong(2),
                    row.getLong(3),
                    row.getString(4),
                    row.getString(5),
                    row.getString(6),
                    row.getString(7),
                    row.getLong(8),
                    row.getLong(9),
                    row.getString(10),
                    row.getBoolean(11),
                    row.getTimestamp(12) == null ? null : row.getTimestamp(12).toInstant(),
                    row.getString(13),
                    row.getString(14),
                    row.getString(15),
                    row.getString(16),
                    row.getString(17),
                    row.getLong(18),
                    row.getBoolean(19)),
            id);
    if (documents.isEmpty()) throw ApiException.hidden();
    Document document = documents.getFirst();
    if (!includeBody) return document;
    return new Document(
        document.id(),
        document.libraryId(),
        document.authorId(),
        document.title(),
        document.filename(),
        payloads.read(id, null, "BODY", document.content()),
        document.status(),
        document.version(),
        document.byteSize(),
        document.sha256(),
        document.restricted(),
        document.deletedAt(),
        document.parseState(),
        document.mediaType(),
        payloads.read(id, null, "LOCATIONS", document.locationsJson()),
        document.warningsJson(),
        document.objectKey(),
        document.contentRevision(),
        document.noteSubmission());
  }

  public long createDocument(
      long library,
      long author,
      String title,
      String filename,
      String text,
      byte[] bytes,
      String sha,
      String objectKey,
      long size) {
    long id =
        insert(
            """
            INSERT INTO knowledge_document(library_id,author_id,title,filename,content,original_data,sha256,byte_size,object_key)
            VALUES (?,?,?,?,?,?,?, ?,?)
            """,
            library,
            author,
            title,
            filename,
            "",
            bytes,
            sha,
            size,
            objectKey);
    jdbc.update(
        "UPDATE knowledge_document SET content=? WHERE id=?",
        payloads.save(id, null, "BODY", text),
        id);
    jdbc.update(
        "UPDATE knowledge_library SET used_bytes=used_bytes+?,version=version+1 WHERE id=?",
        size,
        library);
    jdbc.update(
        """
        INSERT INTO document_task(document_id,actor_id,format,source_object_key,source_filename,state)
        VALUES (?,?,?,?,?,'SUCCEEDED')
        """,
        id,
        author,
        filename.toLowerCase(java.util.Locale.ROOT).endsWith(".md") ? "md" : "txt",
        objectKey,
        filename);
    return id;
  }

  public void requireNewContent(long library, String sha) {
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_document WHERE library_id=? AND sha256=?",
            Long.class,
            library,
            sha)
        > 0) throw new cn.zhixu.knowledge.common.DuplicateContentException();
  }

  public void parsed(long document, String text, String locations, String warnings) {
    String inlineText = payloads.save(document, null, "BODY", text);
    String inlineLocations = payloads.save(document, null, "LOCATIONS", locations);
    jdbc.update(
        "UPDATE knowledge_document SET"
            + " content=?,locations_json=?,warnings_json=?,parse_state='READY',version=version+1"
            + " WHERE id=? AND deleted_at IS NULL",
        inlineText,
        inlineLocations,
        warnings,
        document);
  }

  public void checkQuota(long library, long incomingBytes) {
    long available =
        jdbc.queryForObject(
            "SELECT quota_bytes-used_bytes-reserved_bytes FROM knowledge_library WHERE id=?",
            Long.class,
            library);
    if (incomingBytes > available) throw new ApiException(409, "知识库容量不足，请联系负责人调整配额");
  }

  public Capacity capacity(long library) {
    return jdbc.queryForObject(
        """
        SELECT l.quota_bytes,l.used_bytes,l.reserved_bytes,l.document_limit,
          %s AS used_documents, %s AS reserved_documents
        FROM knowledge_library l WHERE l.id=?
        """
            .formatted(USED_DOCUMENTS, RESERVED_DOCUMENTS),
        (row, index) -> {
          long quota = row.getLong("quota_bytes");
          long used = row.getLong("used_bytes");
          long reserved = row.getLong("reserved_bytes");
          int limit = row.getInt("document_limit");
          long documents = row.getLong("used_documents");
          long pending = row.getLong("reserved_documents");
          return new Capacity(
              quota,
              used,
              reserved,
              Math.max(0, quota - used - reserved),
              limit,
              documents,
              pending,
              limit == 0 ? null : Math.max(0L, limit - documents - pending));
        },
        library);
  }

  // The caller holds the library lock while admitting a new document or upload session.
  public void checkNewDocumentQuota(long library, long incomingBytes) {
    checkQuota(library, incomingBytes);
    boolean full =
        Boolean.TRUE.equals(
            jdbc.queryForObject(
                """
                SELECT CASE WHEN l.document_limit=0 THEN FALSE
                  ELSE l.document_limit <= %s + %s END
                FROM knowledge_library l WHERE l.id=?
                """
                    .formatted(USED_DOCUMENTS, RESERVED_DOCUMENTS),
                Boolean.class,
                library));
    if (full) throw new ApiException(409, "知识库已达到资料数量上限，请联系负责人调整配额");
  }

  public void transition(long id, long version, String previous, String next, String reason) {
    if (jdbc.update(
            "UPDATE knowledge_document SET status=?,review_reason=?,version=version+1 WHERE id=?"
                + " AND version=? AND status=? AND deleted_at IS NULL AND parse_state='READY'",
            next,
            reason,
            id,
            version,
            previous)
        != 1) throw ApiException.conflict();
  }

  public long insert(String sql, Object... arguments) {
    var keys = new GeneratedKeyHolder();
    jdbc.update(
        connection -> {
          var statement = connection.prepareStatement(sql, new String[] {"id"});
          for (int index = 0; index < arguments.length; index++)
            statement.setObject(index + 1, arguments[index]);
          return statement;
        },
        keys);
    return java.util.Objects.requireNonNull(keys.getKey()).longValue();
  }
}
