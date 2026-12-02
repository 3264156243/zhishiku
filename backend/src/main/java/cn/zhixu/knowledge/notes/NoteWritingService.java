package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.notes.NoteWritingSelection.Operation;
import cn.zhixu.knowledge.notes.NoteWritingSelection.Validated;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class NoteWritingService {
  public record Availability(boolean available, String reason) {}

  public record Suggestion(
      UUID candidateId,
      long version,
      int startUtf16,
      int endUtf16,
      String result,
      Instant expiresAt) {}

  public record Application(long version) {}

  private record Candidate(
      long ownerId, long noteId, Validated selection, String text, Instant expires) {}

  private static final int MAX_CANDIDATES = 128;
  private static final int MAX_PER_OWNER = 4;
  private static final Duration LIFETIME = Duration.ofMinutes(4);
  private static final String UNSUPPORTED_NOTE = "选区写作目前仅适用于手工创建的私人笔记";
  private static final String VERSION_CHANGED = "笔记已更新，请重新选择文字";

  private final NoteService notes;
  private final NoteOriginService origins;
  private final NoteWritingModelService model;
  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final Clock clock;
  // Contains generated replacements only. Selection, title and source material are never cached.
  private final LinkedHashMap<UUID, Candidate> pending = new LinkedHashMap<>();

  public NoteWritingService(
      NoteService notes,
      NoteOriginService origins,
      NoteWritingModelService model,
      JdbcTemplate jdbc,
      AuditService audit,
      Clock clock) {
    this.notes = notes;
    this.origins = origins;
    this.model = model;
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
  }

  public Availability availability(String actor, long id) {
    var note = notes.get(actor, id);
    if (note.restricted()) throw ApiException.hidden();
    if (!isManual(note)) return new Availability(false, UNSUPPORTED_NOTE);
    return model.available(actor)
        ? new Availability(true, null)
        : new Availability(false, "当前账号尚未获准使用写作模型");
  }

  public Suggestion generate(
      String actor,
      long id,
      long version,
      int start,
      int end,
      Operation operation,
      String language,
      UUID requestId) {
    long owner = origins.user(actor);
    var note = notes.get(actor, id);
    requireManual(note);
    var selection =
        NoteWritingSelection.validateSaved(note, version, start, end, operation, language);
    var result =
        model.generate(
            actor, id, requestId, operation, language, note.content().substring(start, end));

    // The network call has completed. Re-read the note and the current account policy before
    // returning a suggestion. No database transaction spans the provider call.
    var current = notes.get(actor, id);
    requireManual(current);
    if (current.version() != version) throw changed();
    model.requireAvailable(actor);
    if (owner != origins.user(actor)) throw ApiException.hidden();
    requireFits(current.content(), selection, result);
    Instant expires = clock.instant().plus(LIFETIME);
    UUID candidateId = UUID.randomUUID();
    remember(candidateId, new Candidate(owner, id, selection, result, expires));
    return new Suggestion(candidateId, version, start, end, result, expires);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Application apply(String actor, long id, UUID candidateId) {
    var note = notes.lockForWriting(actor, id);
    requireManual(note);
    long owner = origins.user(actor);
    model.requireAvailable(actor);
    var existing =
        jdbc.queryForList(
            "SELECT result_version FROM note_writing_application WHERE note_id=? AND"
                + " candidate_id=?",
            Long.class,
            id,
            candidateId.toString());
    if (!existing.isEmpty()) return new Application(existing.getFirst());

    var candidate = lookup(candidateId);
    if (candidate == null || candidate.ownerId() != owner || candidate.noteId() != id)
      throw new ApiException(404, "建议已过期或不可用，请重新生成");
    var selection = candidate.selection();
    if (selection.version() != note.version()) throw changed();
    String original = note.content();
    String result = candidate.text();
    requireFits(original, selection, result);
    String content =
        original.substring(0, selection.startUtf16())
            + result
            + original.substring(selection.endUtf16());
    long version = note.version();
    if (!content.equals(note.content())) {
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
