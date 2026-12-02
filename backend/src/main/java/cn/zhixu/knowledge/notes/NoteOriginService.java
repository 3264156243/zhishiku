package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.DocumentAccessSql;
import cn.zhixu.knowledge.content.DocumentValiditySql;
import cn.zhixu.knowledge.content.LibraryMembershipSql;
import cn.zhixu.knowledge.conversation.ConversationService.Evidence;
import cn.zhixu.knowledge.identity.AccountService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

/** Dynamic authorization for every system-derived note, including edited content and revisions. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class NoteOriginService {
  public record Origin(
      long noteId,
      long conversationId,
      long turnId,
      long libraryId,
      String engine,
      String strategy,
      List<Evidence> evidence,
      Instant generatedAt,
      Instant savedAt,
      boolean restricted,
      @com.fasterxml.jackson.annotation.JsonIgnore List<Evidence> contextSources) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final ObjectMapper mapper;
  private final Clock clock;

  public NoteOriginService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      ObjectMapper mapper,
      Clock clock) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.mapper = mapper;
    this.clock = clock;
  }

  public long user(String actor) {
    var user = accounts.require(actor);
    if (user.mustChangePassword()) throw ApiException.forbidden();
    return user.id();
  }

  public List<Evidence> decode(String text) {
    try {
      return mapper.readValue(text, new TypeReference<List<Evidence>>() {});
    } catch (java.io.IOException e) {
      throw new IllegalStateException("Invalid note provenance", e);
    }
  }

  public Map<Long, Origin> access(String actor, Long noteId) {
    long uid = user(actor);
    List<Object> parameters = new ArrayList<>();
    parameters.add(uid);
    if (noteId != null) parameters.add(noteId);
    var origins =
        jdbc.query(
            "SELECT * FROM personal_note_origin WHERE owner_id=?"
                + (noteId == null ? "" : " AND note_id=?")
                + " ORDER BY note_id",
            (r, n) ->
                new Origin(
                    r.getLong("note_id"),
                    r.getLong("conversation_id"),
                    r.getLong("turn_id"),
                    r.getLong("library_id"),
                    r.getString("engine"),
                    r.getString("strategy"),
                    decode(r.getString("evidence_json")),
                    r.getTimestamp("generated_at").toInstant(),
                    r.getTimestamp("saved_at").toInstant(),
                    false,
                    r.getString("context_sources_json") == null
                        ? List.of()
                        : decode(r.getString("context_sources_json"))),
            parameters.toArray());
    if (origins.isEmpty()) {
      user(actor);
      return Map.of();
    }
    var libraries = origins.stream().map(Origin::libraryId).distinct().sorted().toList();
    String libraryParams = String.join(",", Collections.nCopies(libraries.size(), "?"));
    var existing =
        jdbc.query(
            "SELECT id FROM knowledge_library WHERE id IN (" + libraryParams + ") ORDER BY id",
            (r, n) -> r.getLong(1),
            libraries.toArray());
    for (long id : existing) content.lock(id);
    var args = new ArrayList<Object>();
    args.add(uid);
    args.add(uid);
    args.addAll(libraries);
    var allowed =
        new HashSet<>(
            jdbc.query(
                "SELECT l.id FROM knowledge_library l JOIN "
                    + LibraryMembershipSql.FOR_USER
                    + " m ON m.library_id=l.id WHERE l.id IN ("
                    + libraryParams
                    + ") AND l.state<>'DELETED'",
                (r, n) -> r.getLong(1),
                args.toArray()));
    var documentIds =
        origins.stream()
            .flatMap(
                o ->
                    java.util.stream.Stream.concat(
                        o.evidence().stream(), o.contextSources().stream()))
            .map(Evidence::documentId)
            .filter(Objects::nonNull)
            .distinct()
            .toList();
    Map<Long, Long> versions = new HashMap<>();
    if (!documentIds.isEmpty()) {
      args = new ArrayList<>();
      args.addAll(libraries);
      args.add(uid);
      args.add(uid);
      args.addAll(libraries);
      args.addAll(documentIds);
      var now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
      for (int i = 0; i < 4; i++) args.add(now);
      String sql =
          DocumentValiditySql.forLibraries(libraries.size())
              + "SELECT d.id,d.version FROM knowledge_document d JOIN knowledge_library l ON"
              + " l.id=d.library_id JOIN "
              + LibraryMembershipSql.FOR_USER
              + " m ON m.library_id=l.id LEFT"
              + " JOIN document_metadata dm ON dm.document_id=d.id WHERE d.library_id IN ("
              + libraryParams
              + ") AND d.id IN ("
              + String.join(",", Collections.nCopies(documentIds.size(), "?"))
              + ") AND l.state<>'DELETED' AND d.status='PUBLISHED' AND d.parse_state='READY' AND"
              + " d.deleted_at IS NULL AND "
              + DocumentAccessSql.allowed("d", "m.user_id")
              + " AND "
              + DocumentValiditySql.active("d", "dm", "?");
      jdbc.query(
          sql,
          (org.springframework.jdbc.core.RowCallbackHandler)
              r -> versions.put(r.getLong(1), r.getLong(2)),
          args.toArray());
    }
    Map<Long, Origin> result = new HashMap<>();
    for (var o : origins) {
      boolean blocked =
          !allowed.contains(o.libraryId())
              || java.util.stream.Stream.concat(o.evidence().stream(), o.contextSources().stream())
                  .anyMatch(
                      e ->
                          e.unavailable()
                              || e.documentId() == null
                              || !Objects.equals(versions.get(e.documentId()), e.version()));
      result.put(
          o.noteId(),
          new Origin(
              o.noteId(),
              o.conversationId(),
              o.turnId(),
              o.libraryId(),
              o.engine(),
              o.strategy(),
              o.evidence(),
              o.generatedAt(),
              o.savedAt(),
              blocked,
              o.contextSources()));
    }
    user(actor);
    return result;
  }

  public boolean requireReadable(String actor, long noteId) {
    var origin = access(actor, noteId).get(noteId);
    if (origin != null && origin.restricted()) throw ApiException.hidden();
    return origin != null;
  }

  public Origin detail(String actor, long noteId) {
    long uid = user(actor);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM personal_note WHERE id=? AND owner_id=?", Long.class, noteId, uid)
        != 1) throw ApiException.hidden();
    var o = access(actor, noteId).get(noteId);
    if (o != null && o.restricted()) throw ApiException.hidden();
    user(actor);
    return o;
  }
}
