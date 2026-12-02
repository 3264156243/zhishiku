package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.DocumentAccessSql;
import cn.zhixu.knowledge.content.DocumentValiditySql;
import cn.zhixu.knowledge.content.LibraryMembershipSql;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Persistent access constraints on notes whose text has incorporated knowledge-base sources. */
@Service
public class NoteWritingProvenance {
  public record Source(long libraryId, long documentId, long version) {}

  private static final int MAX_SOURCES = 20;
  private static final String SOURCE_TABLES =
      " FROM knowledge_document d JOIN knowledge_library l ON l.id=d.library_id"
          + " LEFT JOIN document_metadata dm ON dm.document_id=d.id";
  private static final String SOURCE_FILTER =
      """
       WHERE d.status='PUBLISHED' AND d.parse_state='READY' AND d.deleted_at IS NULL
        AND l.state<>'DELETED'
        AND NOT EXISTS (SELECT 1 FROM document_purge p WHERE p.document_id=d.id)
      """
          + " AND "
          + DocumentValiditySql.active("d", "dm", "CURRENT_TIMESTAMP(6)");

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final NoteOriginService origins;

  public NoteWritingProvenance(
      JdbcTemplate jdbc, ContentRepository content, NoteOriginService origins) {
    this.jdbc = jdbc;
    this.content = content;
    this.origins = origins;
  }

  static String boundSql(String note) {
    return "EXISTS (SELECT 1 FROM note_writing_source ws WHERE ws.note_id=" + note + ".id)";
  }

  static String blockedSql(String note) {
    return "EXISTS (SELECT 1 FROM note_writing_source ws WHERE ws.note_id="
        + note
        + ".id AND NOT EXISTS (SELECT 1 "
        + SOURCE_TABLES
        + SOURCE_FILTER
        + " AND d.id=ws.document_id AND d.library_id=ws.library_id AND"
        + " d.version=ws.document_version AND "
        + effectiveRead(note + ".owner_id")
        + "))";
  }

  private static String effectiveRead(String user) {
    return LibraryMembershipSql.exists("l.id", user)
        + " AND "
        + DocumentAccessSql.allowed("d", user);
  }

  public void requireReadable(String actor, long noteId) {
    long uid = origins.user(actor);
    if (jdbc.queryForList(
            DocumentValiditySql.forWritingNotes()
                + "SELECT n.id FROM personal_note n WHERE n.owner_id=? AND n.id=? AND NOT "
                + blockedSql("n"),
            Long.class,
            uid,
            uid,
            noteId)
        .isEmpty()) throw ApiException.hidden();
  }

  public List<Source> sources(String actor, long noteId) {
    requireReadable(actor, noteId);
    return loadSources(noteId, origins.user(actor));
  }

  private List<Source> loadSources(long noteId, long uid) {
    return jdbc.query(
        """
        SELECT w.library_id,w.document_id,w.document_version FROM note_writing_source w
        JOIN personal_note n ON n.id=w.note_id
        WHERE w.note_id=? AND n.owner_id=? ORDER BY w.library_id,w.document_id,w.document_version
        """,
        (r, row) -> new Source(r.getLong(1), r.getLong(2), r.getLong(3)),
        noteId,
        uid);
  }

  public void requireSources(String actor, List<Source> sources) {
    if (sources.isEmpty()) return;
    long uid = origins.user(actor);
    for (var source : sources) {
      if (jdbc.queryForList(
              DocumentValiditySql.forDocument()
                  + "SELECT d.id"
                  + SOURCE_TABLES
                  + " JOIN app_user writer ON writer.id=?"
                  + SOURCE_FILTER
                  + " AND d.id=? AND d.library_id=? AND d.version=? AND "
                  + effectiveRead("writer.id"),
              Long.class,
              source.documentId(),
              uid,
              source.documentId(),
              source.libraryId(),
              source.version())
          .isEmpty()) throw ApiException.hidden();
    }
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void bind(String actor, long noteId, List<Source> references) {
    if (references.isEmpty()) return;
    long uid = origins.user(actor);
    if (jdbc.queryForList(
            "SELECT id FROM personal_note WHERE id=? AND owner_id=? FOR UPDATE",
            Long.class,
            noteId,
            uid)
        .isEmpty()) throw ApiException.hidden();
    requireSources(actor, references);
    var existing = loadSources(noteId, uid);
    var added = new LinkedHashSet<>(references);
    added.removeAll(existing);
    if (existing.size() + added.size() > MAX_SOURCES) throw new ApiException(409, "此笔记的写作来源已达上限");
    for (var source : added) {
      jdbc.update(
          "INSERT INTO note_writing_source(note_id,library_id,document_id,document_version) VALUES"
              + " (?,?,?,?)",
          noteId,
          source.libraryId(),
          source.documentId(),
          source.version());
    }
  }

  List<Long> lockLibraries(long noteId, List<Source> extra) {
    var libraries = libraries(noteId, extra);
    for (long library : libraries) content.lock(library);
    return libraries;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void lockLibraries(List<Source> sources) {
    if (sources.isEmpty()) return;
    var locked = lockLibraries(0, sources);
    if (!coveredBy(0, sources, locked)) throw ApiException.conflict();
  }

  boolean coveredBy(long noteId, List<Source> extra, List<Long> locked) {
    return locked.containsAll(libraries(noteId, extra));
  }

  private List<Long> libraries(long noteId, List<Source> extra) {
    var docs = extra.stream().map(Source::documentId).distinct().toList();
    var expectedLibraries = extra.stream().map(Source::libraryId).distinct().toList();
    var args = new ArrayList<Object>();
    args.add(noteId);
    String additionalDocs =
        docs.isEmpty()
            ? ""
            : " UNION SELECT id FROM knowledge_document WHERE id IN ("
                + String.join(",", Collections.nCopies(docs.size(), "?"))
                + ")";
    args.addAll(docs);
    args.add(noteId);
    args.add(noteId);
    String additionalLibraries =
        expectedLibraries.isEmpty()
            ? ""
            : " OR l.id IN ("
                + String.join(",", Collections.nCopies(expectedLibraries.size(), "?"))
                + ")";
    args.addAll(expectedLibraries);
    return jdbc.queryForList(
        "WITH candidate_document AS (SELECT document_id FROM note_writing_source WHERE note_id=?"
            + additionalDocs
            + ") "
            + """
            SELECT l.id FROM knowledge_library l WHERE l.id IN (
              SELECT library_id FROM personal_note_origin WHERE note_id=?
              UNION SELECT library_id FROM note_writing_source WHERE note_id=?
              UNION SELECT d.library_id FROM knowledge_document d
                JOIN candidate_document x ON x.document_id=d.id
              UNION SELECT p.source_library_id FROM document_provenance_library p
                JOIN candidate_document x ON x.document_id=p.document_id
              UNION SELECT p.source_library_id FROM document_provenance_source p
                JOIN candidate_document x ON x.document_id=p.document_id
            )
            """
            + additionalLibraries
            + " ORDER BY l.id",
        Long.class,
        args.toArray());
  }
}
