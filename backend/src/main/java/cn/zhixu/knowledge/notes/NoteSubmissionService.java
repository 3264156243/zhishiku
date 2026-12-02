package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.content.LibraryMembershipSql;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class NoteSubmissionService {
  public record Submission(
      long documentId,
      long libraryId,
      String libraryName,
      long noteVersion,
      String status,
      Instant submittedAt,
      String reviewReason) {}

  public record Target(long id, String name, boolean canSubmit, boolean canRequestEdit) {}

  public record Origin(
      long noteVersion,
      boolean sourceBound,
      String engine,
      Instant generatedAt,
      List<cn.zhixu.knowledge.conversation.ConversationService.Evidence> evidence,
      boolean writingBound) {}

  private record Dependency(long documentId, long libraryId, long version, String kind) {}

  private record DependencyKey(long documentId, String kind) {}

  private record SourcePlan(Set<Long> libraries, Map<DependencyKey, Dependency> dependencies) {}

  private static final String SUBMISSION_SELECT =
      """
      SELECT s.document_id,s.library_id,l.name,s.note_version,d.status,s.submitted_at,d.review_reason
      FROM note_library_submission s JOIN knowledge_document d ON d.id=s.document_id
      JOIN knowledge_library l ON l.id=s.library_id
      """;

  private final JdbcTemplate jdbc;
  private final NoteService notes;
  private final NoteOriginService origins;
  private final NoteWritingProvenance writing;
  private final ContentRepository content;
  private final ContentService workflow;
  private final AuditService audit;
  private final ObjectMapper mapper;

  public NoteSubmissionService(
      JdbcTemplate jdbc,
      NoteService notes,
      NoteOriginService origins,
      NoteWritingProvenance writing,
      ContentRepository content,
      ContentService workflow,
      AuditService audit,
      ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.notes = notes;
    this.origins = origins;
    this.writing = writing;
    this.content = content;
    this.workflow = workflow;
    this.audit = audit;
    this.mapper = mapper;
  }

  public Submission submit(String actor, long noteId, long version, long libraryId) {
    long uid = origins.user(actor);
    var initialSources = sourcePlan(actor, uid, noteId);
    Set<Long> libraries = new TreeSet<>();
    libraries.add(libraryId);
    libraries.addAll(initialSources.libraries());
    for (long library : libraries) content.lock(library);
    if (!content.has(libraryId, uid, "EDIT")) throw ApiException.forbidden();
    content.requireWritable(libraryId);
    content.requireReviewableLibrary(libraryId);
    jdbc.queryForObject("SELECT id FROM app_user WHERE id=? FOR UPDATE", Long.class, uid);
    var versions =
        jdbc.query(
            "SELECT version FROM personal_note WHERE id=? AND owner_id=? FOR UPDATE",
            (r, n) -> r.getLong(1),
            noteId,
            uid);
    if (versions.isEmpty()) throw ApiException.hidden();
    if (versions.getFirst() != version) throw ApiException.conflict();
    // Writing may add dependencies concurrently. A new scope requires rebuilding the full lock
    // set before any note, document, or audit writes.
    var sources = sourcePlan(actor, uid, noteId);
    if (!initialSources.equals(sources)) throw ApiException.conflict();
    var note = notes.get(actor, noteId);
    if (note.restricted()) throw ApiException.hidden();
    var origin = origins.detail(actor, noteId);
    var previous =
        jdbc.query(
            "SELECT document_id FROM note_library_submission WHERE owner_id=? AND note_id=? AND"
                + " note_version=? AND library_id=?",
            (r, n) -> r.getLong(1),
            uid,
            noteId,
            version,
            libraryId);
    if (!previous.isEmpty()) {
      content.requireReadable(previous.getFirst(), uid);
      return submission(previous.getFirst());
    }
    if (note.title().isBlank() || note.title().length() > 200 || note.content().length() > 100000)
      throw new ApiException(400, "笔记标题或正文超过提交范围");
    String filename = "笔记-" + noteId + "-版本" + version + ".md";
    byte[] bytes =
        ("# " + note.title() + "\n\n" + note.content() + "\n").getBytes(StandardCharsets.UTF_8);
    long documentId = workflow.upload(actor, libraryId, filename, bytes);
    jdbc.update("UPDATE knowledge_document SET title=? WHERE id=?", note.title(), documentId);
    jdbc.update(
        "INSERT INTO"
            + " note_library_submission(document_id,owner_id,note_id,note_version,library_id,origin_json)"
            + " VALUES (?,?,?,?,?,?)",
        documentId,
        uid,
        noteId,
        version,
        libraryId,
        encode(origin));
    if (!sources.libraries().isEmpty()) {
      var observations = new LinkedHashMap<>(sources.dependencies());
      for (var source : sources.dependencies().values()) {
        if (source.kind().equals("REQUIRED"))
          for (var successor : successors(source.documentId())) observe(observations, successor);
      }
      for (long library : sources.libraries()) {
        jdbc.update(
            "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
            documentId,
            library);
      }
      for (var source : observations.values())
        jdbc.update(
            "INSERT INTO"
                + " document_provenance_source(document_id,source_document_id,source_library_id,source_version,dependency_kind)"
                + " VALUES (?,?,?,?,?)",
            documentId,
            source.documentId(),
            source.libraryId(),
            source.version(),
            source.kind());
    }
    workflow.transition(actor, documentId, 0, "submit");
    audit.record(actor, "NOTE_SUBMITTED_TO_LIBRARY", "DOCUMENT", documentId);
    origins.user(actor);
    return submission(documentId);
  }

  private SourcePlan sourcePlan(String actor, long uid, long noteId) {
    Set<Long> libraries = new TreeSet<>();
    Map<DependencyKey, Dependency> dependencies = new LinkedHashMap<>();
    for (var source : writing.sources(actor, noteId)) {
      addSource(libraries, dependencies, source.documentId(), source.libraryId(), source.version());
    }
    var stored =
        jdbc.query(
            "SELECT library_id,evidence_json,context_sources_json FROM personal_note_origin WHERE"
                + " note_id=? AND owner_id=?",
            (r, n) ->
                Map.entry(
                    r.getLong(1),
                    java.util.stream.Stream.concat(
                            origins.decode(r.getString(2)).stream(),
                            r.getString(3) == null
                                ? java.util.stream.Stream.empty()
                                : origins.decode(r.getString(3)).stream())
                        .toList()),
            noteId,
            uid);
    for (var entry : stored) {
      libraries.add(entry.getKey());
      for (var evidence : entry.getValue()) {
        if (evidence.documentId() == null || evidence.unavailable()) throw ApiException.hidden();
        var source = content.metadata(evidence.documentId());
        addSource(libraries, dependencies, source.id(), source.libraryId(), evidence.version());
      }
    }
    dependencies.values().forEach(dependency -> libraries.add(dependency.libraryId()));
    return new SourcePlan(libraries, dependencies);
  }

  private void addSource(
      Set<Long> libraries,
      Map<DependencyKey, Dependency> dependencies,
      long document,
      long library,
      long version) {
    observe(dependencies, new Dependency(document, library, version, "REQUIRED"));
    for (var dependency : inherited(document)) observe(dependencies, dependency);
    libraries.addAll(
        jdbc.queryForList(
            "SELECT source_library_id FROM document_provenance_library WHERE document_id=?",
            Long.class,
            document));
  }

  private static void observe(Map<DependencyKey, Dependency> dependencies, Dependency dependency) {
    var key = new DependencyKey(dependency.documentId(), dependency.kind());
    var previous = dependencies.putIfAbsent(key, dependency);
    if (previous != null && !previous.equals(dependency)) throw ApiException.conflict();
  }

  private List<Dependency> inherited(long document) {
    return jdbc.query(
        "SELECT source_document_id,source_library_id,source_version,dependency_kind FROM"
            + " document_provenance_source WHERE document_id=?",
        (r, n) -> new Dependency(r.getLong(1), r.getLong(2), r.getLong(3), r.getString(4)),
        document);
  }

  private List<Dependency> successors(long document) {
    return jdbc.query(
        DocumentValiditySql.forDocument()
            + "SELECT DISTINCT d.id,d.library_id,d.version FROM replacement_walk w JOIN"
            + " knowledge_document d ON d.id=w.successor_id",
        (r, n) -> new Dependency(r.getLong(1), r.getLong(2), r.getLong(3), "SUCCESSOR"),
        document);
  }

  private String encode(Object value) {
    if (value == null) return null;
    try {
      return mapper.writeValueAsString(value);
    } catch (java.io.IOException e) {
      throw new IllegalStateException("Cannot encode note provenance", e);
    }
  }

  private Submission submission(long id) {
    return jdbc.queryForObject(
        SUBMISSION_SELECT + " WHERE s.document_id=?", NoteSubmissionService::receipt, id);
  }

  private static Submission receipt(java.sql.ResultSet row, int index)
      throws java.sql.SQLException {
    return new Submission(
        row.getLong(1),
        row.getLong(2),
        row.getString(3),
        row.getLong(4),
        row.getString(5),
        row.getTimestamp(6).toInstant(),
        row.getString(7));
  }

  public List<Target> targets(String actor, long note, long version) {
    long uid = origins.user(actor);
    var current = notes.get(actor, note);
    if (current.restricted()) throw ApiException.hidden();
    if (current.version() != version) throw ApiException.conflict();
    var libraries =
        content.libraries(uid).stream()
            .filter(
                library ->
                    "ACTIVE".equals(library.state()) && !"PERSONAL".equals(library.libraryType()))
            .toList();
    var withoutEdit =
        libraries.stream()
            .filter(library -> !library.permissions().contains("EDIT"))
            .map(ContentRepository.Library::id)
            .toList();
    Set<Long> requestable =
        withoutEdit.isEmpty()
            ? Set.of()
            : new HashSet<>(
                jdbc.queryForList(
                    "SELECT library_id FROM library_access_entry WHERE enabled=TRUE AND"
                        + " expires_at>CURRENT_TIMESTAMP(6) AND library_id IN ("
                        + String.join(",", Collections.nCopies(withoutEdit.size(), "?"))
                        + ")",
                    Long.class,
                    withoutEdit.toArray()));
    origins.user(actor);
    return libraries.stream()
        .map(
            library ->
                new Target(
                    library.id(),
                    library.name(),
                    library.permissions().contains("EDIT"),
                    requestable.contains(library.id())))
        .toList();
  }

  public List<Submission> list(String actor, long note) {
    long uid = origins.user(actor);
    origins.requireReadable(actor, note);
    if (notes.get(actor, note).restricted()) throw ApiException.hidden();
    var receipts =
        jdbc.query(
            SUBMISSION_SELECT
                + " JOIN "
                + LibraryMembershipSql.FOR_USER
                + " m ON m.library_id=l.id WHERE s.owner_id=? AND"
                + " s.note_id=? AND l.state<>'DELETED' AND d.deleted_at IS NULL AND "
                + DocumentAccessSql.allowed("d", "m.user_id")
                + " ORDER BY s.submitted_at DESC,s.document_id DESC LIMIT 100",
            NoteSubmissionService::receipt,
            uid,
            uid,
            uid,
            note);
    origins.user(actor);
    return receipts;
  }

  public Origin origin(String actor, long document) {
    long uid = origins.user(actor);
    content.requireReadable(document, uid);
    var results =
        jdbc.query(
            """
            SELECT s.note_version,s.origin_json,EXISTS (
              SELECT 1 FROM document_provenance_source p WHERE p.document_id=s.document_id)
            FROM note_library_submission s WHERE s.document_id=?
            """,
            (r, n) -> {
              String value = r.getString(2);
              try {
                var origin =
                    value == null ? null : mapper.readValue(value, NoteOriginService.Origin.class);
                boolean writingBound = origin == null && r.getBoolean(3);
                return new Origin(
                    r.getLong(1),
                    origin != null || writingBound,
                    origin == null ? null : origin.engine(),
                    origin == null ? null : origin.generatedAt(),
                    origin == null ? List.of() : origin.evidence(),
                    writingBound);
              } catch (java.io.IOException e) {
                throw new IllegalStateException("Invalid submission provenance", e);
              }
            },
            document);
    content.requireReadable(document, uid);
    return results.isEmpty() ? null : results.getFirst();
  }
}
