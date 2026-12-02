package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.DocumentAccessSql;
import cn.zhixu.knowledge.content.DocumentValiditySql;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.content.LibraryMembershipSql;
import cn.zhixu.knowledge.content.RevisionService;
import cn.zhixu.knowledge.storage.DownloadTarget;
import java.io.IOException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Private, version-pinned references to existing knowledge library originals. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class NoteAttachmentService {
  public record Attachment(
      long id,
      Long documentId,
      Long revision,
      String title,
      String filename,
      Long byteSize,
      boolean canDownload,
      boolean available) {}

  public record Snapshot(long version, List<Attachment> attachments) {}

  private record Reference(long id, long documentId, long revision) {}

  private record LockedNote(long userId, long version, List<Reference> references) {}

  private record Source(Attachment attachment, boolean current) {}

  private static final int MAX_ATTACHMENTS = 10;
  private static final String SOURCE_SQL =
      DocumentValiditySql.forDocument()
          + """
          SELECT d.title,m.can_download,
            (r.revision_number IS NULL OR r.revision_number=d.content_revision) AS is_current,
            CASE WHEN r.revision_number IS NULL OR r.revision_number=d.content_revision
              THEN d.filename ELSE r.filename END AS filename,
            CASE WHEN r.revision_number IS NULL OR r.revision_number=d.content_revision
              THEN d.byte_size ELSE r.byte_size END AS byte_size
          FROM knowledge_document d
          JOIN knowledge_library l ON l.id=d.library_id
          JOIN %s m ON m.library_id=l.id
          LEFT JOIN document_metadata dm ON dm.document_id=d.id
          LEFT JOIN document_revision r ON r.document_id=d.id AND r.revision_number=?
          WHERE d.id=? AND l.state<>'DELETED' AND d.status='PUBLISHED' AND d.parse_state='READY'
            AND d.deleted_at IS NULL
            AND NOT EXISTS(SELECT 1 FROM document_purge p WHERE p.document_id=d.id)
            AND (d.content_revision=? OR
              (r.state='PUBLISHED' AND r.parse_state='READY' AND r.purged_at IS NULL))
            AND %s AND %s
          """
              .formatted(
                  LibraryMembershipSql.FOR_USER,
                  DocumentAccessSql.allowed("d", "m.user_id"),
                  DocumentValiditySql.active("d", "dm", "?"));

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final NoteOriginService origins;
  private final NoteWritingProvenance writing;
  private final GovernanceService governance;
  private final RevisionService revisions;
  private final AuditService audit;
  private final Clock clock;

  public NoteAttachmentService(
      JdbcTemplate jdbc,
      ContentRepository content,
      NoteOriginService origins,
      NoteWritingProvenance writing,
      GovernanceService governance,
      RevisionService revisions,
      AuditService audit,
      Clock clock) {
    this.jdbc = jdbc;
    this.content = content;
    this.origins = origins;
    this.writing = writing;
    this.governance = governance;
    this.revisions = revisions;
    this.audit = audit;
    this.clock = clock;
  }

  /** Joins the caller's export transaction, holding the note and source library locks. */
  public Snapshot forExport(String actor, long note, Long expectedVersion) {
    var locked = lock(actor, note, null, expectedVersion);
    return snapshot(actor, locked);
  }

  public Snapshot add(String actor, long note, long version, long document, long revision) {
    var locked = lock(actor, note, document, version);
    var reference = new Reference(0L, document, revision);
    if (source(locked.userId(), reference) == null) throw ApiException.hidden();
    if (locked.references().stream()
        .anyMatch(existing -> existing.documentId() == document && existing.revision() == revision))
      return snapshot(actor, locked);
    if (locked.references().size() >= MAX_ATTACHMENTS) throw new ApiException(409, "每篇笔记最多关联10个附件");

    long attachment =
        content.insert(
            "INSERT INTO personal_note_attachment(note_id,document_id,revision_number)"
                + " VALUES (?,?,?)",
            note,
            document,
            revision);
    return changed(actor, note, locked, attachment, "NOTE_ATTACHMENT_ADDED");
  }

  public Snapshot remove(String actor, long note, long attachment, long version) {
    var locked = lock(actor, note, null, version);
    if (jdbc.update(
            "DELETE FROM personal_note_attachment WHERE note_id=? AND id=?", note, attachment)
        != 1) throw ApiException.hidden();
    return changed(actor, note, locked, attachment, "NOTE_ATTACHMENT_REMOVED");
  }

  @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = IOException.class)
  public void download(String actor, long note, long attachment, DownloadTarget target)
      throws IOException {
    var locked = lock(actor, note, null, null);
    var reference = reference(locked, attachment);
    var source = requireDownload(locked.userId(), reference);
    transfer(actor, note, locked, reference, source, target);
    audit.record(actor, "NOTE_ATTACHMENT_DOWNLOADED", "NOTE_ATTACHMENT", attachment);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = IOException.class)
  public void writeOriginal(String actor, long note, Attachment attachment, DownloadTarget target)
      throws IOException {
    var locked = lock(actor, note, null, null);
    var reference = reference(locked, attachment.id());
    var allowed = requireDownload(locked.userId(), reference);
    if (!allowed.attachment().equals(attachment)) throw ApiException.conflict();
    transfer(actor, note, locked, reference, allowed, target);
  }

  private Reference reference(LockedNote locked, long attachment) {
    return locked.references().stream()
        .filter(item -> item.id() == attachment)
        .findFirst()
        .orElseThrow(ApiException::hidden);
  }

  private void transfer(
      String actor,
      long note,
      LockedNote locked,
      Reference reference,
      Source source,
      DownloadTarget target)
      throws IOException {
    DownloadTarget checked =
        (filename, length) -> {
          origins.requireReadable(actor, note);
          writing.requireReadable(actor, note);
          if (!source.equals(requireDownload(locked.userId(), reference))
              || length != source.attachment().byteSize()) throw ApiException.conflict();
          return target.begin(source.attachment().filename(), length);
        };
    if (source.current()) governance.download(actor, reference.documentId(), checked);
    else revisions.download(actor, reference.documentId(), reference.revision(), checked);
  }

  private Source requireDownload(long user, Reference reference) {
    var current = source(user, reference);
    if (current == null) throw ApiException.hidden();
    if (!current.attachment().canDownload()) throw ApiException.forbidden();
    return current;
  }

  private Snapshot changed(
      String actor, long note, LockedNote locked, long attachment, String action) {
    jdbc.update(
        "UPDATE personal_note SET attachment_version=attachment_version+1 WHERE id=?", note);
    audit.record(actor, action, "NOTE_ATTACHMENT", attachment);
    return snapshot(actor, new LockedNote(locked.userId(), locked.version() + 1, references(note)));
  }

  private Snapshot snapshot(String actor, LockedNote locked) {
    var rows =
        locked.references().stream()
            .map(
                reference -> {
                  var result = source(locked.userId(), reference);
                  if (result == null)
                    return new Attachment(
                        reference.id(), null, null, null, null, null, false, false);
                  return result.attachment();
                })
            .toList();
    origins.user(actor);
    return new Snapshot(locked.version(), rows);
  }

  private LockedNote lock(String actor, long note, Long extraDocument, Long expectedVersion) {
    long user = origins.user(actor);
    if (noteVersions(note, user, false).isEmpty()) throw ApiException.hidden();
    var libraries = sourceLibraries(note, extraDocument);
    for (long library : libraries) content.lock(library);
    var versions = noteVersions(note, user, true);
    if (versions.isEmpty()) throw ApiException.hidden();
    // The first query may race an attachment added in another library. Do not lock out of order.
    if (!libraries.containsAll(sourceLibraries(note, extraDocument))) throw ApiException.conflict();
    origins.requireReadable(actor, note);
    writing.requireReadable(actor, note);
    long version = versions.getFirst();
    if (expectedVersion != null && expectedVersion != version) throw ApiException.conflict();
    return new LockedNote(user, version, references(note));
  }

  private List<Long> noteVersions(long note, long user, boolean lock) {
    return jdbc.queryForList(
        "SELECT attachment_version FROM personal_note WHERE id=? AND owner_id=?"
            + (lock ? " FOR UPDATE" : ""),
        Long.class,
        note,
        user);
  }

  private List<Long> sourceLibraries(long note, Long extraDocument) {
    return jdbc.queryForList(
        """
        WITH candidate_document AS (
          SELECT document_id FROM personal_note_attachment WHERE note_id=?
          UNION
          SELECT document_id FROM note_writing_source WHERE note_id=?
          UNION
          SELECT id FROM knowledge_document WHERE id=?
        )
        SELECT l.id FROM knowledge_library l WHERE l.id IN (
          SELECT library_id FROM personal_note_origin WHERE note_id=?
          UNION
          SELECT library_id FROM note_writing_source WHERE note_id=?
          UNION
          SELECT d.library_id FROM knowledge_document d
          JOIN candidate_document x ON x.document_id=d.id
          UNION
          SELECT p.source_library_id FROM document_provenance_library p
          JOIN candidate_document x ON x.document_id=p.document_id
          UNION
          SELECT p.source_library_id FROM document_provenance_source p
          JOIN candidate_document x ON x.document_id=p.document_id
        ) ORDER BY l.id
        """,
        Long.class,
        note,
        note,
        extraDocument,
        note,
        note);
  }

  private List<Reference> references(long note) {
    return jdbc.query(
        """
        SELECT id,document_id,revision_number FROM personal_note_attachment
        WHERE note_id=? ORDER BY id
        """,
        (row, index) -> new Reference(row.getLong(1), row.getLong(2), row.getLong(3)),
        note);
  }

  private Source source(long user, Reference reference) {
    var now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    return jdbc
        .query(
            SOURCE_SQL,
            (row, index) ->
                new Source(
                    new Attachment(
                        reference.id(),
                        reference.documentId(),
                        reference.revision(),
                        row.getString("title"),
                        row.getString("filename"),
                        row.getLong("byte_size"),
                        row.getBoolean("can_download"),
                        true),
                    row.getBoolean("is_current")),
            reference.documentId(),
            user,
            user,
            reference.revision(),
            reference.documentId(),
            reference.revision(),
            now,
            now,
            now,
            now)
        .stream()
        .findFirst()
        .orElse(null);
  }
}
