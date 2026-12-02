package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.EvaluationSetService.Question;
import cn.zhixu.knowledge.content.EvaluationSetService.Scenario;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.conversation.ConversationService.EvaluationCandidate;
import cn.zhixu.knowledge.conversation.ConversationService.Turn;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class EvaluationAnswerService {
  public enum AnswerGrade {
    CORRECT,
    PARTIAL,
    INCORRECT
  }

  public enum GroundingGrade {
    SUFFICIENT,
    PARTIAL,
    INSUFFICIENT
  }

  public enum CitationGrade {
    ACCURATE,
    INACCURATE
  }

  public record Review(
      long version,
      AnswerGrade answerGrade,
      GroundingGrade groundingGrade,
      Boolean refusalCorrect,
      List<CitationGrade> citations,
      String note,
      Instant reviewedAt) {}

  public record Row(int position, Scenario scenario, String state) {}

  public record Ratio(int numerator, int denominator) {}

  public record Summary(
      List<Row> rows,
      Ratio correctAnswers,
      Ratio sufficientGrounding,
      Ratio accurateCitations,
      Ratio correctRefusals) {}

  public record Detail(Row row, Question question, Turn turn, Review review) {}

  private record Saved(int position, Long turnId, Review review) {}

  private final EvaluationRunService runs;
  private final EvaluationSetService sets;
  private final ConversationService conversations;
  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final ObjectMapper mapper;

  public EvaluationAnswerService(
      EvaluationRunService runs,
      EvaluationSetService sets,
      ConversationService conversations,
      JdbcTemplate jdbc,
      AuditService audit,
      ObjectMapper mapper) {
    this.runs = runs;
    this.sets = sets;
    this.conversations = conversations;
    this.jdbc = jdbc;
    this.audit = audit;
    this.mapper = mapper;
  }

  private List<Question> questions(
      String actor, long library, long set, long snapshot, long run, boolean write) {
    if (!runs.ownedRun(actor, library, set, snapshot, run, write).status().equals("COMPLETE"))
      throw new ApiException(409, "请先完成检索运行");
    // The raw scenarios of hidden questions remain protected. Their position can still be shown
    // when an existing review was attached before the evidence became inaccessible.
    return sets.detail(actor, library, set, snapshot).questions();
  }

  private boolean eligible(Question question) {
    return question.scenario() == Scenario.ANSWERABLE
        || question.scenario() == Scenario.CONFLICT
        || question.scenario() == Scenario.NO_ANSWER;
  }

  private Question question(List<Question> questions, int position, boolean requireVisible) {
    return questions.stream()
        .filter(q -> q.position() == position)
        .filter(q -> eligible(q) || (!requireVisible && !q.available()))
        .findFirst()
        .orElseThrow(ApiException::hidden);
  }

  private Map<Integer, Saved> saved(long run, Integer position) {
    String sql =
        """
        SELECT position_no,turn_id,version_no,answer_grade,grounding_grade,refusal_correct,
          citation_grades,review_note,reviewed_at
        FROM evaluation_answer_review WHERE run_id=?
        """;
    return jdbc
        .query(
            sql + (position == null ? "" : " AND position_no=?"),
            (r, n) -> {
              var reviewed = r.getTimestamp(9);
              var answer = r.getString(4);
              var grounding = r.getString(5);
              var review =
                  new Review(
                      r.getLong(3),
                      answer == null ? null : AnswerGrade.valueOf(answer),
                      grounding == null ? null : GroundingGrade.valueOf(grounding),
                      r.getObject(6, Boolean.class),
                      decode(r.getString(7)),
                      r.getString(8),
                      reviewed == null ? null : reviewed.toInstant());
              return new Saved(r.getInt(1), r.getObject(2, Long.class), review);
            },
            position == null ? new Object[] {run} : new Object[] {run, position})
        .stream()
        .collect(Collectors.toMap(Saved::position, Function.identity()));
  }

  private List<CitationGrade> decode(String json) {
    if (json == null) return List.of();
    try {
      return mapper.readValue(json, new TypeReference<List<CitationGrade>>() {});
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Invalid stored review", failure);
    }
  }

  private Turn visible(Question question, Turn turn) {
    return question.available()
            && turn != null
            && turn.question().equals(question.question())
            && turn.evidenceAssessment().availableCount()
                == turn.evidenceAssessment().selectedCount()
        ? turn
        : null;
  }

  private Row row(Question question, Saved saved, Turn turn) {
    String status =
        !question.available()
            ? "EVIDENCE_UNAVAILABLE"
            : saved == null
                ? "NOT_LINKED"
                : turn == null
                    ? "SOURCE_UNAVAILABLE"
                    : saved.review().reviewedAt() == null ? "NEEDS_REVIEW" : "REVIEWED";
    return new Row(question.position(), question.scenario(), status);
  }

  public Summary summary(String actor, long library, long set, long snapshot, long run) {
    var questions = questions(actor, library, set, snapshot, run, false);
    var saved = saved(run, null);
    var turns =
        conversations
            .evaluationAnswers(
                actor,
                library,
                saved.values().stream()
                    .map(Saved::turnId)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList(),
                false)
            .stream()
            .collect(Collectors.toMap(Turn::id, Function.identity()));
    var rows = new ArrayList<Row>();
    int correct = 0,
        answers = 0,
        sufficient = 0,
        grounded = 0,
        accurate = 0,
        citations = 0,
        refused = 0,
        refusals = 0;
    for (var question : questions) {
      var record = saved.get(question.position());
      if (!eligible(question) && record == null) continue;
      var turn =
          record == null || record.turnId() == null
              ? null
              : visible(question, turns.get(record.turnId()));
      rows.add(row(question, record, turn));
      if (turn == null || record.review().reviewedAt() == null) continue;
      var review = record.review();
      if (review.answerGrade() != null) {
        answers++;
        if (review.answerGrade() == AnswerGrade.CORRECT) correct++;
      }
      if (review.groundingGrade() != null) {
        grounded++;
        if (review.groundingGrade() == GroundingGrade.SUFFICIENT) sufficient++;
      }
      if (review.refusalCorrect() != null) {
        refusals++;
        if (review.refusalCorrect()) refused++;
      }
      citations += review.citations().size();
      accurate +=
          (int) review.citations().stream().filter(g -> g == CitationGrade.ACCURATE).count();
    }
    return new Summary(
        List.copyOf(rows),
        new Ratio(correct, answers),
        new Ratio(sufficient, grounded),
        new Ratio(accurate, citations),
        new Ratio(refused, refusals));
  }

  public List<EvaluationCandidate> candidates(
      String actor, long library, long set, long snapshot, long run, int position) {
    var question = question(questions(actor, library, set, snapshot, run, false), position, true);
    if (saved(run, position).containsKey(position)) throw ApiException.conflict();
    return conversations.evaluationCandidates(actor, library, question.question());
  }

  private Turn turn(String actor, long library, Question question, Long turnId, boolean lock) {
    if (!question.available() || turnId == null) return null;
    return visible(
        question,
        conversations.evaluationAnswers(actor, library, List.of(turnId), lock).stream()
            .findFirst()
            .orElse(null));
  }

  public Detail detail(
      String actor, long library, long set, long snapshot, long run, int position) {
    var question = question(questions(actor, library, set, snapshot, run, false), position, false);
    var stored = saved(run, position).get(position);
    if (!question.available() && stored == null) throw ApiException.hidden();
    var turn = stored == null ? null : turn(actor, library, question, stored.turnId(), false);
    return new Detail(
        row(question, stored, turn),
        question.available() ? question : null,
        turn,
        turn == null ? null : stored.review());
  }

  public void attach(
      String actor, long library, long set, long snapshot, long run, int position, long turnId) {
    var question = question(questions(actor, library, set, snapshot, run, true), position, true);
    var stored = saved(run, position).get(position);
    if (stored != null) {
      if (Objects.equals(stored.turnId(), turnId)) return;
      throw ApiException.conflict();
    }
    if (turn(actor, library, question, turnId, true) == null) throw ApiException.hidden();
    jdbc.update(
        "INSERT INTO evaluation_answer_review(run_id,position_no,turn_id) VALUES (?,?,?)",
        run,
        position,
        turnId);
    audit.record(actor, "EVALUATION_ANSWER_ATTACHED", "EVALUATION_RUN", run + ":" + position);
  }

  public void review(
      String actor,
      long library,
      long set,
      long snapshot,
      long run,
      int position,
      long version,
      AnswerGrade answer,
      GroundingGrade grounding,
      Boolean refusal,
      List<CitationGrade> citations,
      String note) {
    var question = question(questions(actor, library, set, snapshot, run, true), position, true);
    var stored = saved(run, position).get(position);
    if (stored == null) throw ApiException.hidden();
    if (stored.review().version() != version) throw ApiException.conflict();
    var turn = turn(actor, library, question, stored.turnId(), true);
    if (turn == null) throw ApiException.hidden();
    boolean noAnswer = question.scenario() == Scenario.NO_ANSWER;
    if (noAnswer
        ? (refusal == null || answer != null || grounding != null)
        : (refusal != null || answer == null || grounding == null))
      throw new ApiException(400, "请按题目场景完成评分");
    if (citations.size() != turn.evidence().size() || citations.stream().anyMatch(Objects::isNull))
      throw new ApiException(400, "请为每条引用填写准确性");
    if (citations.isEmpty()
        && (grounding == GroundingGrade.SUFFICIENT || grounding == GroundingGrade.PARTIAL))
      throw new ApiException(400, "无引用的答案须标为依据不足");
    String encoded;
    try {
      encoded = mapper.writeValueAsString(citations);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException(failure);
    }
    jdbc.update(
        """
        UPDATE evaluation_answer_review SET version_no=version_no+1,answer_grade=?,grounding_grade=?,
          refusal_correct=?,citation_grades=?,review_note=?,reviewed_at=CURRENT_TIMESTAMP(6)
        WHERE run_id=? AND position_no=?
        """,
        answer == null ? null : answer.name(),
        grounding == null ? null : grounding.name(),
        refusal,
        encoded,
        KnowledgeQualityAccess.text(note, 500, false, "复核备注"),
        run,
        position);
    audit.record(actor, "EVALUATION_ANSWER_REVIEWED", "EVALUATION_RUN", run + ":" + position);
  }
}
