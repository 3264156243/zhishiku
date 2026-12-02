package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.EvaluationSetService.Reference;
import cn.zhixu.knowledge.content.EvaluationSetService.Scenario;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.search.FulltextSearchService;
import cn.zhixu.knowledge.search.FulltextSearchService.PermissionObservation;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class EvaluationPermissionService {
  public record Trial(long id, int position, String status, Instant completedAt) {}

  public record Task(long id, Instant issuedAt) {}

  public record Target(long id, String title, long version) {}

  private record Assigned(
      long id,
      long library,
      long issuer,
      String status,
      String scenario,
      String question,
      Long document,
      Long version) {}

  private final EvaluationRunService runs;
  private final EvaluationSetService sets;
  private final KnowledgeQualityAccess access;
  private final AccountService accounts;
  private final ContentRepository content;
  private final FulltextSearchService search;
  private final JdbcTemplate jdbc;
  private final AuditService audit;

  public EvaluationPermissionService(
      EvaluationRunService runs,
      EvaluationSetService sets,
      KnowledgeQualityAccess access,
      AccountService accounts,
      ContentRepository content,
      FulltextSearchService search,
      JdbcTemplate jdbc,
      AuditService audit) {
    this.runs = runs;
    this.sets = sets;
    this.access = access;
    this.accounts = accounts;
    this.content = content;
    this.search = search;
    this.jdbc = jdbc;
    this.audit = audit;
  }

  public List<Trial> trials(String actor, long library, long set, long snapshot, long run) {
    runs.ownedRun(actor, library, set, snapshot, run, false);
    return jdbc.query(
        """
        SELECT id,position_no,status,completed_at FROM evaluation_permission_trial
        WHERE run_id=? ORDER BY position_no
        """,
        (r, n) -> {
          var completed = r.getTimestamp(4);
          return new Trial(
              r.getLong(1),
              r.getInt(2),
              r.getString(3),
              completed == null ? null : completed.toInstant());
        },
        run);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 12)
  public long assign(
      String actor,
      long library,
      long set,
      long snapshot,
      long run,
      int position,
      String testerName,
      Long document,
      Long documentVersion) {
    if (!runs.ownedRun(actor, library, set, snapshot, run, true).status().equals("COMPLETE"))
      throw new ApiException(409, "请先完成检索运行");
    var question = question(actor, library, set, snapshot, position);
    if (question.scenario() != Scenario.NO_LIBRARY_ACCESS
        && question.scenario() != Scenario.DOCUMENT_RESTRICTED)
      throw new ApiException(400, "请选择权限验证题目");
    if (jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM evaluation_permission_trial WHERE run_id=? AND position_no=?
            """,
            Long.class,
            run,
            position)
        != 0) throw new ApiException(409, "该题已经分派");
    long issuer = access.check(actor, library, true);
    long tester = tester(testerName, issuer);
    boolean readable = canRead(tester, library);
    Long version = null;
    if (question.scenario() == Scenario.NO_LIBRARY_ACCESS) {
      if (document != null || documentVersion != null || readable)
        throw new ApiException(409, "测试账号须无该库的阅读权限");
    } else {
      if (document == null || documentVersion == null || !readable)
        throw new ApiException(409, "请选择白名单资料和可阅读该库的测试账号");
      var target = content.metadata(document);
      var reference = new Reference(document, target.version());
      if (target.libraryId() != library
          || target.version() != documentVersion
          || !target.restricted()
          || !available(issuer, library, reference)
          || listed(document, tester)) throw new ApiException(409, "请选择当前可见且未向测试账号开放的白名单资料");
      if (search.observePermission(actor, question.question(), library, document)
          != PermissionObservation.TARGET_PRESENT)
        throw new ApiException(409, "管理账号的检索前十条中未命中该资料，请核对题目或目标资料");
      version = target.version();
    }
    long id =
        content.insert(
            """
            INSERT INTO evaluation_permission_trial(run_id,position_no,tester_id,document_id,document_version)
            VALUES (?,?,?,?,?)
            """,
            run,
            position,
            tester,
            document,
            version);
    audit.record(actor, "EVALUATION_PERMISSION_ASSIGNED", "EVALUATION_PERMISSION_TRIAL", id);
    return id;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 12)
  public List<Target> targets(
      String actor, long library, long set, long snapshot, long run, int position) {
    if (!runs.ownedRun(actor, library, set, snapshot, run, false).status().equals("COMPLETE"))
      throw new ApiException(409, "请先完成检索运行");
    var question = question(actor, library, set, snapshot, position);
    if (question.scenario() != Scenario.DOCUMENT_RESTRICTED) throw ApiException.hidden();
    return search
        .search(actor, question.question(), library, null, null, 1, 10, "fulltext")
        .items()
        .stream()
        .filter(item -> content.metadata(item.id()).restricted())
        .map(item -> new Target(item.id(), item.title(), item.version()))
        .toList();
  }

  private EvaluationSetService.Question question(
      String actor, long library, long set, long snapshot, int position) {
    return sets.detail(actor, library, set, snapshot).questions().stream()
        .filter(row -> row.position() == position && row.available())
        .findFirst()
        .orElseThrow(ApiException::hidden);
  }

  private long tester(String name, long issuer) {
    var ids =
        jdbc.query(
            """
            SELECT id FROM app_user WHERE username=? AND enabled=TRUE AND must_change_password=FALSE
              AND system_role='USER' AND id<>?
            """,
            (r, n) -> r.getLong(1),
            name.strip(),
            issuer);
    if (ids.isEmpty()) throw new ApiException(409, "请选择已启用、可正常登录的独立普通测试账号");
    return ids.getFirst();
  }

  public List<Task> inbox(String actor, long before) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    return jdbc.query(
        """
        SELECT id,issued_at FROM evaluation_permission_trial
        WHERE tester_id=? AND status='PENDING' AND id<? ORDER BY id DESC LIMIT 20
        """,
        (r, n) -> new Task(r.getLong(1), r.getTimestamp(2).toInstant()),
        account.id(),
        before);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 12)
  public void execute(String actor, long id) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    long tester = account.id();
    long library = assigned(id, tester).library();
    content.lock(library);
    var assignment = assigned(id, tester);
    if (assignment.status().equals("WITHDRAWN")) throw ApiException.hidden();
    if (!assignment.status().equals("PENDING")) return;
    String status = "CONFIG_CHANGED";
    if (account.systemRole().equals("USER") && runnable(assignment, tester)) {
      var observation =
          search.observePermission(actor, assignment.question(), library, assignment.document());
      var expected =
          assignment.scenario().equals("NO_LIBRARY_ACCESS")
              ? PermissionObservation.LIBRARY_HIDDEN
              : PermissionObservation.TARGET_ABSENT;
      status = observation == expected ? "PROTECTED" : "UNEXPECTED_RESULT";
    }
    accounts.require(actor);
    finish(actor, id, status);
  }

  private Assigned assigned(long id, long tester) {
    return jdbc
        .query(
            """
            SELECT t.id,s.library_id,r.actor_id,t.status,q.scenario,q.question,t.document_id,t.document_version
            FROM evaluation_permission_trial t JOIN evaluation_run r ON r.id=t.run_id
            JOIN evaluation_set s ON s.id=r.set_id
            JOIN evaluation_question q ON q.set_id=r.set_id AND q.version_no=r.snapshot AND q.position_no=t.position_no
            WHERE t.id=? AND t.tester_id=?
            """,
            (r, n) ->
                new Assigned(
                    r.getLong(1),
                    r.getLong(2),
                    r.getLong(3),
                    r.getString(4),
                    r.getString(5),
                    r.getString(6),
                    r.getObject(7, Long.class),
                    r.getObject(8, Long.class)),
            id,
            tester)
        .stream()
        .findFirst()
        .orElseThrow(ApiException::hidden);
  }

  private boolean runnable(Assigned task, long tester) {
    long library = task.library();
    if (jdbc.queryForObject(
                """
                SELECT COUNT(*) FROM knowledge_library l JOIN app_user u ON u.id=?
                WHERE l.id=? AND l.state='ACTIVE' AND u.enabled=TRUE AND u.must_change_password=FALSE
                """,
                Long.class,
                task.issuer(),
                library)
            != 1
        || !canRead(task.issuer(), library)
        || !content.canManage(library, task.issuer())) return false;
    if (task.scenario().equals("NO_LIBRARY_ACCESS")) return !canRead(tester, library);
    return task.scenario().equals("DOCUMENT_RESTRICTED")
        && task.document() != null
        && canRead(tester, library)
        && !listed(task.document(), tester)
        && available(task.issuer(), library, new Reference(task.document(), task.version()))
        && content.metadata(task.document()).restricted();
  }

  private boolean canRead(long who, long library) {
    return !content.accessibleLibraryIds(who, library).isEmpty();
  }

  private boolean listed(long document, long who) {
    return jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM document_acl WHERE document_id=? AND user_id=?
            """,
            Long.class,
            document,
            who)
        > 0;
  }

  private boolean available(long who, long library, Reference reference) {
    return sets.availableEvidence(who, library, List.of(reference)).contains(reference);
  }

  public void withdraw(String actor, long library, long set, long snapshot, long run, long id) {
    runs.ownedRun(actor, library, set, snapshot, run, true);
    var status =
        trials(actor, library, set, snapshot, run).stream()
            .filter(row -> row.id() == id)
            .map(Trial::status)
            .findFirst()
            .orElseThrow(ApiException::hidden);
    if (status.equals("WITHDRAWN")) return;
    if (!status.equals("PENDING")) throw ApiException.conflict();
    finish(actor, id, "WITHDRAWN");
  }

  private void finish(String actor, long id, String status) {
    jdbc.update(
        """
        UPDATE evaluation_permission_trial SET status=?,completed_at=CURRENT_TIMESTAMP(6) WHERE id=?
        """,
        status,
        id);
    audit.record(actor, "EVALUATION_PERMISSION_" + status, "EVALUATION_PERMISSION_TRIAL", id);
  }
}
