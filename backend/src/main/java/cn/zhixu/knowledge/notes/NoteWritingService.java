package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.notes.NoteWritingProvenance.Source;
import cn.zhixu.knowledge.notes.NoteWritingSelection.Operation;
import cn.zhixu.knowledge.notes.NoteWritingSelection.Validated;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class NoteWritingService {
  public record Availability(boolean available, String reason, boolean referencesAllowed) {}

  public record Suggestion(
      UUID candidateId,
      long version,
      int startUtf16,
      int endUtf16,
      String result,
      Instant expiresAt) {}

  public record Application(long version) {}

  private record Candidate(
      long ownerId,
      long noteId,
      Validated selection,
      String text,
      Instant expires,
      List<Source> sources) {}

  private static final int MAX_CANDIDATES = 128;
  private static final int MAX_PER_OWNER = 4;
  private static final Duration LIFETIME = Duration.ofMinutes(4);
  private static final String UNSUPPORTED_NOTE = "选区写作目前仅适用于手工创建的私人笔记";
  private static final String VERSION_CHANGED = "笔记已更新，请重新选择文字";

  private final NoteService notes;
  private final NoteOriginService origins;
  private final NoteWritingModelService model;
  private final NoteWritingReferences references;
  private final NoteWritingProvenance provenance;
  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final Clock clock;
  // Keeps the generated replacement and source versions, without storing the original excerpts.
  private final LinkedHashMap<UUID, Candidate> pending = new LinkedHashMap<>();

  public NoteWritingService(
      NoteService notes,
      NoteOriginService origins,
      NoteWritingModelService model,
      NoteWritingReferences references,
      NoteWritingProvenance provenance,
      JdbcTemplate jdbc,
      AuditService audit,
      Clock clock) {
    this.notes = notes;
    this.origins = origins;
    this.model = model;
    this.references = references;
    this.provenance = provenance;
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
  }

  public Availability availability(String actor, long id) {
    var note = notes.get(actor, id);
    if (note.restricted()) throw ApiException.hidden();
    if (!isManual(note)) return new Availability(false, UNSUPPORTED_NOTE, false);
    if (!model.available(actor)) return new Availability(false, "当前账号尚未获准使用写作模型", false);
    if (note.writingBound() && !references.approved(provenance.sources(actor, id)))
      return new Availability(false, "这篇笔记所用资料尚未获准用于写作", false);
    return new Availability(true, null, references.enabled());
  }

  public NoteWritingReferences.Preview reference(
      String actor, long id, NoteWritingReferences.Request requested) {
    var note = notes.get(actor, id);
    requireManual(note);
    model.requireAvailable(actor);
    if (note.writingBound()) references.requireApproved(provenance.sources(actor, id));
    var preview = references.resolve(actor, List.of(requested)).getFirst();
    requireCurrent(actor, id, note.version(), List.of(preview.source()));
    return preview.preview();
  }

  public Suggestion generate(
      String actor,
      long id,
      long version,
      int start,
      int end,
      Operation operation,
      String language,
      UUID requestId,
      List<NoteWritingReferences.Request> requested) {
    long owner = origins.user(actor);
    var note = notes.get(actor, id);
    requireManual(note);
    notes.requireUnmasked(actor, note);
    var selection =
        NoteWritingSelection.validateSaved(note, version, start, end, operation, language);
    model.requireAvailable(actor);
    var resolved = references.resolve(actor, requested);
    var sources =
        Stream.concat(
                provenance.sources(actor, id).stream(),
                resolved.stream().map(NoteWritingReferences.Resolved::source))
            .distinct()
            .toList();
    requireCurrent(actor, id, version, sources);
    var result =
        model.generate(
            actor,
            id,
            requestId,
            operation,
            language,
            note.content().substring(start, end),
            resolved.stream().map(item -> item.preview().excerpt()).toList(),
            () -> requireCurrent(actor, id, version, sources));

    // The network call has completed. Re-read the note and the current account policy before
    // returning a suggestion. No database transaction spans the provider call.
    var current = requireCurrent(actor, id, version, sources);
    model.requireAvailable(actor);
    if (owner != origins.user(actor)) throw ApiException.hidden();
    requireFits(current.content(), selection, result);
    Instant expires = clock.instant().plus(LIFETIME);
    UUID candidateId = UUID.randomUUID();
    remember(candidateId, new Candidate(owner, id, selection, result, expires, sources));
    return new Suggestion(candidateId, version, start, end, result, expires);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Application apply(String actor, long id, UUID candidateId) {
    long owner = origins.user(actor);
    var initial = lookup(candidateId);
    var sources = owned(initial, owner, id) ? initial.sources() : List.<Source>of();
    var note = notes.lockForWriting(actor, id, sources);
    requireManual(note);
    model.requireAvailable(actor);
    if (note.writingBound()) references.requireApproved(provenance.sources(actor, id));
    var existing =
        jdbc.queryForList(
            "SELECT result_version FROM note_writing_application WHERE note_id=? AND"
                + " candidate_id=?",
            Long.class,
            id,
            candidateId.toString());
    if (!existing.isEmpty()) return new Application(existing.getFirst());

    var candidate = lookup(candidateId);
    if (!owned(candidate, owner, id)) throw new ApiException(404, "建议已过期或不可用，请重新生成");
    var selection = candidate.selection();
    if (selection.version() != note.version()) throw changed();
    references.requireApproved(candidate.sources());
    provenance.requireSources(actor, candidate.sources());
    String original = note.content();
    String result = candidate.text();
    requireFits(original, selection, result);
    String content =
        original.substring(0, selection.startUtf16())
            + result
            + original.substring(selection.endUtf16());
    long version = note.version();
    if (!content.equals(note.content())) {
      provenance.bind(actor, id, candidate.sources());
      version = notes.update(actor, id, note.title(), content, note.version()).version();
      audit.record(actor, "NOTE_WRITING_APPLIED", "NOTE", id + ":" + version);
    }
    jdbc.update(
        "INSERT INTO note_writing_application(note_id,candidate_id,result_version) VALUES (?,?,?)",
        id,
        candidateId.toString(),
        version);
    origins.user(actor);
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            forget(candidateId);
          }
        });
    return new Application(version);
  }

  private NoteService.Note requireCurrent(
      String actor, long id, long version, List<Source> sources) {
    var note = notes.get(actor, id);
    requireManual(note);
    if (note.version() != version) throw changed();
    references.requireApproved(sources);
    provenance.requireSources(actor, sources);
    return note;
  }

  private static boolean owned(Candidate candidate, long owner, long id) {
    return candidate != null && candidate.ownerId() == owner && candidate.noteId() == id;
  }

  private static void requireFits(String content, Validated selection, String text) {
    int start = selection.startUtf16();
    int end = selection.endUtf16();
    if (content.length() - (end - start) + text.length() > NoteService.MAX_CONTENT_LENGTH)
      throw new ApiException(422, "替换后超过笔记正文长度上限，请缩短选区或改用总结");
  }

  private static boolean isManual(NoteService.Note note) {
    return "MANUAL".equals(note.origin());
  }

  private static void requireManual(NoteService.Note note) {
    if (note.restricted()) throw ApiException.hidden();
    if (!isManual(note)) throw new ApiException(403, UNSUPPORTED_NOTE);
  }

  private static ApiException changed() {
    return new ApiException(409, VERSION_CHANGED);
  }

  private synchronized void remember(UUID id, Candidate candidate) {
    removeExpired();
    var ownerCandidates =
        pending.entrySet().stream()
            .filter(entry -> entry.getValue().ownerId() == candidate.ownerId())
            .map(java.util.Map.Entry::getKey)
            .toList();
    if (ownerCandidates.size() >= MAX_PER_OWNER) pending.remove(ownerCandidates.getFirst());
    if (pending.size() >= MAX_CANDIDATES) pending.pollFirstEntry();
    pending.put(id, candidate);
  }

  private synchronized Candidate lookup(UUID id) {
    removeExpired();
    return pending.get(id);
  }

  private synchronized void forget(UUID id) {
    pending.remove(id);
  }

  @Scheduled(fixedDelay = 30_000)
  synchronized void removeExpired() {
    Instant now = clock.instant();
    pending.values().removeIf(candidate -> !candidate.expires().isAfter(now));
  }
}
