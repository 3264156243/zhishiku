package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.conversation.ConversationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class ConversationNoteService {
  private final ConversationService conversations;
  private final NoteService notes;
  private final NoteOriginService security;
  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;
  private final AuditService audit;

  public ConversationNoteService(
      ConversationService conversations,
      NoteService notes,
      NoteOriginService security,
      JdbcTemplate jdbc,
      ObjectMapper mapper,
      AuditService audit) {
    this.conversations = conversations;
    this.notes = notes;
    this.security = security;
    this.jdbc = jdbc;
    this.mapper = mapper;
    this.audit = audit;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public NoteService.Note save(String actor, long conversation, long turn, long version) {
    // Lock library via current authorization before acquiring the owner quota lock.
    var detail = conversations.detail(actor, conversation);
    if (detail.conversation().libraryId() <= 0) throw new ApiException(409, "跨库会话暂不支持转存笔记");
    long uid = security.user(actor);
    jdbc.queryForObject("SELECT id FROM app_user WHERE id=? FOR UPDATE", Long.class, uid);
    var selected =
        detail.turns().stream()
            .filter(t -> t.id() == turn)
            .findFirst()
            .orElseThrow(ApiException::hidden);
    if (!selected.context().available()
        || selected.evidence().stream().anyMatch(ConversationService.Evidence::unavailable))
      throw new ApiException(409, "来源已失效或发生变化，无法转存，请重新检索");
    // A future real model must implement derived-content policy before being allowed to use this
    // path.
    if (!selected.engine().equals("mock-v1")) throw new ApiException(409, "该模型的笔记转存策略尚未配置");
    var existing =
        jdbc.query(
            "SELECT note_id FROM personal_note_origin WHERE owner_id=? AND turn_id=?",
            (r, n) -> r.getLong(1),
            uid,
            turn);
    if (!existing.isEmpty()) return notes.get(actor, existing.getFirst());
    if (detail.conversation().version() != version) throw ApiException.conflict();
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM personal_note_origin WHERE owner_id=?", Long.class, uid)
        >= 200) throw new ApiException(409, "最多保留200篇问答来源笔记");
    String title =
        selected
            .question()
            .codePoints()
            .limit(100)
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
            .toString();
    String body =
        "## 问题\n\n"
            + selected.question()
            + "\n\n## 模拟回答\n\n"
            + selected.answer()
            + "\n\n来源以受控引用单独显示。";
    long note = notes.create(actor, title, body);
    String evidence;
    String contextSources;
    try {
      evidence = mapper.writeValueAsString(selected.evidence());
      contextSources =
          mapper.writeValueAsString(
              conversations.noteContextDependencies(actor, conversation, turn));
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
    jdbc.update(
        "INSERT INTO"
            + " personal_note_origin(note_id,owner_id,conversation_id,turn_id,library_id,engine,strategy,evidence_json,generated_at,context_sources_json)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?)",
        note,
        uid,
        conversation,
        turn,
        detail.conversation().libraryId(),
        selected.engine(),
        selected.strategy(),
        evidence,
        Timestamp.from(selected.createdAt()),
        contextSources);
    audit.record(actor, "CONVERSATION_SAVED_TO_NOTE", "NOTE", note);
    security.user(actor);
    return notes.get(actor, note);
  }
}
