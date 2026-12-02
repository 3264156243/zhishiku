package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class EvaluationSetService {
  public enum Scenario {
    UNLABELED,
    ANSWERABLE,
    NO_ANSWER,
    CONFLICT,
    NO_LIBRARY_ACCESS,
    DOCUMENT_RESTRICTED
  }

  public record Reference(long documentId, long version) {}

  public record Question(
      int position,
      String question,
      Scenario scenario,
      String expectedAnswer,
      List<Reference> evidence,
      boolean available) {}

  public record SetRow(long id, String name, long draftVersion, long latestFrozen) {}

  public record Frozen(long version, Instant frozenAt) {}

  public record Detail(SetRow set, long snapshot, List<Question> questions) {}

  public record Page(List<SetRow> items, Long nextBefore) {}

  public record History(List<Frozen> items, Long nextBefore) {}

  private final KnowledgeQualityAccess access;
  private final ContentRepository content;
  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final ObjectMapper mapper;

  public EvaluationSetService(
      KnowledgeQualityAccess access,
      ContentRepository content,
      JdbcTemplate jdbc,
      AuditService audit,
      ObjectMapper mapper) {
    this.access = access;
    this.content = content;
    this.jdbc = jdbc;
    this.audit = audit;
    this.mapper = mapper;
  }

  public Page list(String actor, long library, long before) {
    access.lock(actor, library, true, false);
    if (before < 1) throw new ApiException(400, "评测集分页无效");
    var rows =
        jdbc.query(
            "SELECT id,name,draft_version,latest_frozen FROM evaluation_set WHERE library_id=? AND"
                + " id<? ORDER BY id DESC LIMIT 31",
            (r, n) -> new SetRow(r.getLong(1), r.getString(2), r.getLong(3), r.getLong(4)),
            library,
            before);
    return new Page(rows.stream().limit(30).toList(), rows.size() > 30 ? rows.get(29).id() : null);
  }

  public SetRow create(String actor, long library, String name) {
    access.lock(actor, library, true, true);
    name = KnowledgeQualityAccess.text(name, 100, true, "评测集名称");
    long id =
        content.insert("INSERT INTO evaluation_set(library_id,name) VALUES (?,?)", library, name);
    jdbc.update("INSERT INTO evaluation_snapshot(set_id,version_no) VALUES (?,0)", id);
    audit.record(actor, "EVALUATION_SET_CREATED", "EVALUATION_SET", id);
    return set(library, id);
  }

  private SetRow set(long library, long id) {
    return jdbc
        .query(
            "SELECT id,name,draft_version,latest_frozen FROM evaluation_set WHERE library_id=? AND"
                + " id=?",
            (r, n) -> new SetRow(r.getLong(1), r.getString(2), r.getLong(3), r.getLong(4)),
            library,
            id)
        .stream()
        .findFirst()
        .orElseThrow(ApiException::hidden);
  }

  private String encode(List<Reference> evidence) {
    try {
      return mapper.writeValueAsString(evidence);
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  private List<Reference> decode(String evidence) {
    try {
      return mapper.readValue(evidence, new TypeReference<List<Reference>>() {});
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  private List<Question> questions(long set, long snapshot) {
    return jdbc.query(
        "SELECT position_no,question,scenario,expected_answer,evidence_json FROM"
            + " evaluation_question WHERE set_id=? AND version_no=? ORDER BY position_no",
        (r, n) ->
            new Question(
                r.getInt(1),
                r.getString(2),
                Scenario.valueOf(r.getString(3)),
                r.getString(4),
                decode(r.getString(5)),
                true),
        set,
        snapshot);
  }

  Set<Reference> availableEvidence(long user, long library, List<Reference> references) {
    if (references.isEmpty()) return Set.of();
    var documentIds = references.stream().map(Reference::documentId).distinct().toList();
    var parameters = new ArrayList<Object>(List.of(library, user, user, library));
    parameters.addAll(documentIds);
    String markers = String.join(",", Collections.nCopies(documentIds.size(), "?"));
    String query =
        DocumentValiditySql.forLibraries(1)
            + " SELECT d.id,d.version FROM knowledge_document d JOIN knowledge_library l ON"
            + " l.id=d.library_id JOIN "
            + LibraryMembershipSql.FOR_USER
            + " m ON m.library_id=l.id LEFT JOIN document_metadata dm ON dm.document_id=d.id WHERE"
            + " d.library_id=? AND d.id IN ("
            + markers
            + ") AND d.status='PUBLISHED' AND d.parse_state='READY' AND "
            + ContentRepository.VISIBLE
            + " AND "
            + DocumentValiditySql.active("d", "dm", "CURRENT_TIMESTAMP(6)");
    return new HashSet<>(
        jdbc.query(
            query, (r, n) -> new Reference(r.getLong(1), r.getLong(2)), parameters.toArray()));
  }

  private void requireEvidence(long user, long library, List<Reference> references) {
    if (!availableEvidence(user, library, references).containsAll(references))
      throw new ApiException(409, "标准证据当前不可用，请重新选择已发布的有效资料");
  }

  public Detail detail(String actor, long library, long id, long snapshot) {
    long user = access.lock(actor, library, true, false);
    var set = set(library, id);
    if (snapshot < 0 || snapshot > set.latestFrozen()) throw ApiException.hidden();
    var rows = questions(id, snapshot);
    var evidence =
        availableEvidence(
            user, library, rows.stream().flatMap(q -> q.evidence().stream()).toList());
    var visible =
        rows.stream()
            .map(
                q ->
                    evidence.containsAll(q.evidence())
                        ? q
                        : new Question(q.position(), null, null, null, List.of(), false))
            .toList();
    access.check(actor, library, true);
    return new Detail(set, snapshot, visible);
  }

  public History history(String actor, long library, long id, long before) {
    access.lock(actor, library, true, false);
    set(library, id);
    if (before < 1) throw new ApiException(400, "版本分页无效");
    var rows =
        jdbc.query(
            "SELECT version_no,frozen_at FROM evaluation_snapshot WHERE set_id=? AND version_no>0"
                + " AND version_no<? ORDER BY version_no DESC LIMIT 31",
            (r, n) -> new Frozen(r.getLong(1), r.getTimestamp(2).toInstant()),
            id,
            before);
    return new History(
        rows.stream().limit(30).toList(), rows.size() > 30 ? rows.get(29).version() : null);
  }

  public Detail save(
      String actor,
      long library,
      long id,
      int position,
      long version,
      String question,
      Scenario scenario,
      String answer,
      List<Reference> evidence) {
    long user = access.lock(actor, library, true, true);
    requireVersion(set(library, id), version);
    requirePosition(position);
    question = KnowledgeQualityAccess.text(question, 256, true, "问题");
    answer = KnowledgeQualityAccess.text(answer, 2000, false, "可接受答案");
    if (scenario == null
        || evidence == null
        || evidence.size() > 5
        || evidence.stream()
            .anyMatch(ref -> ref == null || ref.documentId() < 1 || ref.version() < 0)
        || evidence.stream().map(Reference::documentId).distinct().count() != evidence.size())
      throw new ApiException(400, "请选择场景和最多5份不同标准证据");
    boolean needsEvidence = scenario == Scenario.ANSWERABLE || scenario == Scenario.CONFLICT;
    if (needsEvidence
        && (answer.isEmpty() || evidence.size() < (scenario == Scenario.CONFLICT ? 2 : 1)))
      throw new ApiException(400, "已标注的回答题需要答案和标准证据，冲突题至少需要两份证据");
    if (!needsEvidence && (!evidence.isEmpty() || !answer.isEmpty()))
      throw new ApiException(400, "待标注题和拒答场景只填写问题");
    requireEvidence(user, library, evidence);
    jdbc.update(
        "DELETE FROM evaluation_question WHERE set_id=? AND version_no=0 AND position_no=?",
        id,
        position);
    jdbc.update(
        "INSERT INTO"
            + " evaluation_question(set_id,version_no,position_no,question,scenario,expected_answer,evidence_json)"
            + " VALUES (?,0,?,?,?,?,?)",
        id,
        position,
        question,
        scenario.name(),
        answer,
        encode(evidence));
    bump(id, version);
    audit.record(actor, "EVALUATION_QUESTION_SAVED", "EVALUATION_SET", id);
    return detail(actor, library, id, 0);
  }

  public Detail remove(String actor, long library, long id, int position, long version) {
    access.lock(actor, library, true, true);
    requireVersion(set(library, id), version);
    requirePosition(position);
    if (jdbc.update(
            "DELETE FROM evaluation_question WHERE set_id=? AND version_no=0 AND position_no=?",
            id,
            position)
        != 1) throw ApiException.hidden();
    bump(id, version);
    audit.record(actor, "EVALUATION_QUESTION_REMOVED", "EVALUATION_SET", id);
    return detail(actor, library, id, 0);
  }

  public Frozen freeze(String actor, long library, long id, long version) {
    long user = access.lock(actor, library, true, true);
    var row = set(library, id);
    requireVersion(row, version);
    var questions = questions(id, 0);
    if (questions.isEmpty() || questions.stream().anyMatch(q -> q.scenario() == Scenario.UNLABELED))
      throw new ApiException(409, "请至少保存一道题，并完成全部问题的标注");
    requireEvidence(
        user, library, questions.stream().flatMap(q -> q.evidence().stream()).distinct().toList());
    long next = row.latestFrozen() + 1;
    jdbc.update(
        "INSERT INTO evaluation_snapshot(set_id,version_no,frozen_at) VALUES"
            + " (?,?,CURRENT_TIMESTAMP(6))",
        id,
        next);
    jdbc.update(
        "INSERT INTO"
            + " evaluation_question(set_id,version_no,position_no,question,scenario,expected_answer,evidence_json)"
            + " SELECT set_id,?,position_no,question,scenario,expected_answer,evidence_json FROM"
            + " evaluation_question WHERE set_id=? AND version_no=0",
        next,
        id);
    bump(id, version);
    jdbc.update("UPDATE evaluation_set SET latest_frozen=? WHERE id=?", next, id);
    audit.record(actor, "EVALUATION_SET_FROZEN", "EVALUATION_SET", id + ":" + next);
    return jdbc.queryForObject(
        "SELECT frozen_at FROM evaluation_snapshot WHERE set_id=? AND version_no=?",
        (r, n) -> new Frozen(next, r.getTimestamp(1).toInstant()),
        id,
        next);
  }

  private void bump(long id, long version) {
    if (jdbc.update(
            "UPDATE evaluation_set SET draft_version=draft_version+1 WHERE id=? AND"
                + " draft_version=?",
            id,
            version)
        != 1) throw ApiException.conflict();
  }

  private static void requireVersion(SetRow row, long version) {
    if (version != row.draftVersion()) throw ApiException.conflict();
  }

  private static void requirePosition(int position) {
    if (position < 1 || position > 100) throw new ApiException(400, "题目位置须为1至100");
  }
}
