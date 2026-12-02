package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.EvaluationSetService.Question;
import cn.zhixu.knowledge.content.EvaluationSetService.Reference;
import cn.zhixu.knowledge.search.FulltextSearchService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class EvaluationRunService {
  private static final int TOP_K = 10;
  private static final int STEP_SECONDS = 12;
  private static final String MODE = "fulltext";
  private static final String RUN_COLUMNS =
      "SELECT id,status,created_at,finished_at FROM evaluation_run";

  public record Run(long id, String status, Instant createdAt, Instant finishedAt) {}

  public record Page(List<Run> items, Long nextBefore) {}

  public record Step(String status, int remaining, Integer nextPosition) {}

  public record Row(
      int position,
      String outcome,
      String engine,
      Integer targetCount,
      Integer matchCount,
      List<Reference> hits,
      Long durationMs,
      Instant executedAt) {}

  public record Detail(
      Run run,
      long snapshot,
      String mode,
      int topK,
      int total,
      int completed,
      int scored,
      int matchedEvidence,
      int expectedEvidence,
      Double recallAt10,
      int zeroHitNoAnswer,
      int noAnswerSearched,
      int permissionPending,
      int timedOut,
      int unavailable,
      Integer nextPosition,
      List<Row> rows) {}

  private final KnowledgeQualityAccess access;
  private final EvaluationSetService datasets;
  private final ContentRepository content;
  private final FulltextSearchService search;
  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final ObjectMapper mapper;
  private final TransactionTemplate stepTransaction;

  public EvaluationRunService(
      KnowledgeQualityAccess access,
      EvaluationSetService datasets,
      ContentRepository content,
      FulltextSearchService search,
      JdbcTemplate jdbc,
      AuditService audit,
      ObjectMapper mapper,
      PlatformTransactionManager transactions) {
    this.access = access;
    this.datasets = datasets;
    this.content = content;
    this.search = search;
    this.jdbc = jdbc;
    this.audit = audit;
    this.mapper = mapper;
    stepTransaction = new TransactionTemplate(transactions);
    stepTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    stepTransaction.setTimeout(STEP_SECONDS);
  }

  private Run runRow(ResultSet row, int index) throws SQLException {
    var finished = row.getTimestamp(4);
    return new Run(
        row.getLong(1),
        row.getString(2),
        row.getTimestamp(3).toInstant(),
        finished == null ? null : finished.toInstant());
  }

  private Run own(long set, long snapshot, long user, long run) {
    return jdbc
        .query(
            RUN_COLUMNS + " WHERE set_id=? AND snapshot=? AND actor_id=? AND id=?",
            this::runRow,
            set,
            snapshot,
            user,
            run)
        .stream()
        .findFirst()
        .orElseThrow(ApiException::hidden);
  }

  private static void frozen(long snapshot) {
    if (snapshot < 1) throw new ApiException(400, "请选择冻结版评测集");
  }

  Run ownedRun(String actor, long library, long set, long snapshot, long run, boolean write) {
    frozen(snapshot);
    long user = access.lock(actor, library, true, write);
    // A valid run is bound to the snapshot; the snapshot is bound to the selected library.
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM evaluation_set WHERE id=? AND library_id=?",
            Long.class,
            set,
            library)
        != 1) throw ApiException.hidden();
    return own(set, snapshot, user, run);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Page list(String actor, long library, long set, long snapshot, long before) {
    frozen(snapshot);
    long user = access.lock(actor, library, true, false);
    datasets.detail(actor, library, set, snapshot);
    if (before < 1) throw new ApiException(400, "评测分页无效");
    var rows =
        jdbc.query(
            RUN_COLUMNS
                + " WHERE set_id=? AND snapshot=? AND actor_id=? AND id<? ORDER BY id DESC LIMIT"
                + " 21",
            this::runRow,
            set,
            snapshot,
            user,
            before);
    return new Page(rows.stream().limit(20).toList(), rows.size() > 20 ? rows.get(19).id() : null);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Run create(String actor, long library, long set, long snapshot, String key) {
    frozen(snapshot);
    if (key == null
        || !key.matches(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
      throw new ApiException(400, "运行标识无效");
    key = key.toLowerCase(Locale.ROOT);
    long user = access.lock(actor, library, true, true);
    if (datasets.detail(actor, library, set, snapshot).questions().isEmpty())
      throw new ApiException(409, "冻结版没有可评测题目");
    var replay =
        jdbc.query(
            RUN_COLUMNS + " WHERE set_id=? AND snapshot=? AND actor_id=? AND request_key=?",
            this::runRow,
            set,
            snapshot,
            user,
            key);
    if (!replay.isEmpty()) return replay.getFirst();
    var active =
        jdbc.query(
            RUN_COLUMNS + " WHERE set_id=? AND snapshot=? AND actor_id=? AND status='RUNNING'",
            this::runRow,
            set,
            snapshot,
            user);
    if (!active.isEmpty()) throw new ApiException(409, "此冻结版已有运行，请继续或结束该运行");
    long id =
        content.insert(
            "INSERT INTO evaluation_run(set_id,snapshot,actor_id,request_key) VALUES (?,?,?,?)",
            set,
            snapshot,
            user,
            key);
    audit.record(actor, "EVALUATION_RUN_CREATED", "EVALUATION_RUN", id);
    return own(set, snapshot, user, id);
  }

  private List<Row> stored(long run) {
    return jdbc.query(
        "SELECT"
            + " position_no,outcome,engine,target_count,match_count,hits_json,duration_ms,executed_at"
            + " FROM evaluation_retrieval_result WHERE run_id=? ORDER BY position_no",
        (r, n) -> {
          try {
            return new Row(
                r.getInt(1),
                r.getString(2),
                r.getString(3),
                r.getInt(4),
                r.getInt(5),
                mapper.readValue(r.getString(6), new TypeReference<List<Reference>>() {}),
                r.getLong(7),
                r.getTimestamp(8).toInstant());
          } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Invalid stored evaluation evidence", failure);
          }
        },
        run);
  }

  private static Row hidden(int position) {
    return new Row(position, "CURRENTLY_HIDDEN", null, null, null, List.of(), null, null);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Detail detail(String actor, long library, long set, long snapshot, long id) {
    frozen(snapshot);
    long user = access.lock(actor, library, true, false);
    var run = own(set, snapshot, user, id);
    var questions = datasets.detail(actor, library, set, snapshot).questions();
    var byPosition = new HashMap<Integer, Question>();
    for (var question : questions) byPosition.put(question.position(), question);
    var stored = stored(id);
    var completed = stored.stream().map(Row::position).collect(java.util.stream.Collectors.toSet());
    // Limit each evidence query even for collections with 100 questions and 10 hits per question.
    var hits = stored.stream().flatMap(row -> row.hits().stream()).distinct().toList();
    Set<Reference> available = new HashSet<>();
    for (int i = 0; i < hits.size(); i += 100)
      available.addAll(
          datasets.availableEvidence(
              user, library, hits.subList(i, Math.min(hits.size(), i + 100))));
    var rows = new ArrayList<Row>();
    int scored = 0,
        matched = 0,
        expected = 0,
        zero = 0,
        noAnswer = 0,
        permission = 0,
        timeout = 0,
        unavailable = 0;
    double sum = 0;
    for (var row : stored) {
      var question = byPosition.get(row.position());
      if (question == null
          || (!question.available() && !row.outcome().equals("EVIDENCE_UNAVAILABLE"))
          || !available.containsAll(row.hits())) {
        rows.add(hidden(row.position()));
        unavailable++;
        continue;
      }
      rows.add(row);
      switch (row.outcome()) {
        case "PERMISSION_PENDING" -> permission++;
        case "TIMEOUT" -> timeout++;
        case "EVIDENCE_UNAVAILABLE" -> unavailable++;
        case "SEARCHED" -> {
          if (row.targetCount() > 0) {
            scored++;
            matched += row.matchCount();
            expected += row.targetCount();
            sum += (double) row.matchCount() / row.targetCount();
          }
          if (question.scenario() == EvaluationSetService.Scenario.NO_ANSWER) {
            noAnswer++;
            if (row.hits().isEmpty()) zero++;
          }
        }
        default -> throw new IllegalStateException("Invalid evaluation outcome");
      }
    }
    access.check(actor, library, true);
    return new Detail(
        run,
        snapshot,
        MODE,
        TOP_K,
        questions.size(),
        stored.size(),
        scored,
        matched,
        expected,
        scored == 0 ? null : sum / scored,
        zero,
        noAnswer,
        permission,
        timeout,
        unavailable,
        nextPosition(run.status(), questions, completed),
        List.copyOf(rows));
  }

  private static Integer nextPosition(
      String status, List<Question> questions, Set<Integer> completed) {
    if (!status.equals("RUNNING")) return null;
    return questions.stream()
        .map(Question::position)
        .filter(position -> !completed.contains(position))
        .findFirst()
        .orElse(null);
  }

  public Step next(String actor, long library, long set, long snapshot, long id, int position) {
    frozen(snapshot);
    if (position < 1 || position > 100) throw new ApiException(400, "题号无效");
    long start = System.nanoTime();
    try {
      return stepTransaction.execute(
          status -> step(actor, library, set, snapshot, id, position, start, false));
    } catch (QueryTimeoutException | TransactionTimedOutException timeout) {
      return stepTransaction.execute(
          status -> step(actor, library, set, snapshot, id, position, start, true));
    }
  }

  private Step step(
      String actor,
      long library,
      long set,
      long snapshot,
      long id,
      int position,
      long start,
      boolean timedOut) {
    long user = access.lock(actor, library, true, true);
    var run = own(set, snapshot, user, id);
    var questions = datasets.detail(actor, library, set, snapshot).questions();
    var completed =
        new HashSet<>(
            jdbc.queryForList(
                "SELECT position_no FROM evaluation_retrieval_result WHERE run_id=?",
                Integer.class,
                id));
    int remaining = questions.size() - completed.size();
    Integer next = nextPosition(run.status(), questions, completed);
    if (completed.contains(position)) return new Step(run.status(), remaining, next);
    if (next == null || next != position) throw ApiException.conflict();
    var question =
        questions.stream()
            .filter(q -> q.position() == position)
            .findFirst()
            .orElseThrow(ApiException::conflict);
    String outcome;
    String engine = null;
    int targets = 0, matched = 0;
    List<Reference> hits = List.of();
    if (!question.available()) outcome = "EVIDENCE_UNAVAILABLE";
    else if (question.scenario() == EvaluationSetService.Scenario.NO_LIBRARY_ACCESS
        || question.scenario() == EvaluationSetService.Scenario.DOCUMENT_RESTRICTED)
      outcome = "PERMISSION_PENDING";
    else if (timedOut) outcome = "TIMEOUT";
    else {
      var result = search.search(actor, question.question(), library, null, null, 1, TOP_K, MODE);
      hits = result.items().stream().map(item -> new Reference(item.id(), item.version())).toList();
      targets = question.evidence().size();
      matched = (int) question.evidence().stream().filter(hits::contains).count();
      engine = result.engine();
      outcome = "SEARCHED";
    }
    access.check(actor, library, true);
    String encoded;
    try {
      encoded = mapper.writeValueAsString(hits);
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException(ex);
    }
    jdbc.update(
        "INSERT INTO"
            + " evaluation_retrieval_result(run_id,position_no,outcome,engine,target_count,match_count,hits_json,duration_ms)"
            + " VALUES (?,?,?,?,?,?,?,?)",
        id,
        position,
        outcome,
        engine,
        targets,
        matched,
        encoded,
        (System.nanoTime() - start) / 1_000_000L);
    if (remaining == 1) {
      finish(actor, id, "COMPLETE");
      return new Step("COMPLETE", 0, null);
    }
    completed.add(position);
    return new Step("RUNNING", remaining - 1, nextPosition("RUNNING", questions, completed));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void cancel(String actor, long library, long set, long snapshot, long id) {
    frozen(snapshot);
    long user = access.lock(actor, library, true, true);
    datasets.detail(actor, library, set, snapshot);
    var run = own(set, snapshot, user, id);
    if (run.status().equals("CANCELLED")) return;
    if (!run.status().equals("RUNNING")) throw ApiException.conflict();
    finish(actor, id, "CANCELLED");
  }

  private void finish(String actor, long id, String status) {
    jdbc.update(
        "UPDATE evaluation_run SET status=?,finished_at=CURRENT_TIMESTAMP(6) WHERE id=?",
        status,
        id);
    audit.record(actor, "EVALUATION_RUN_" + status, "EVALUATION_RUN", id);
  }
}
