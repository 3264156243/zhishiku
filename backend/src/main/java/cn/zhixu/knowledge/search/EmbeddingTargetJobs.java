package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.model.EmbeddingProfile;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class EmbeddingTargetJobs {
  public record Job(
      String generationId,
      long documentId,
      long targetVersion,
      String state,
      long version,
      long generationVersion,
      int completedChunks,
      int totalChunks,
      int attempts,
      String errorCode,
      String appliedBuildId,
      EmbeddingProfile profile) {}

  public record Lease(
      String id,
      String actor,
      long authVersion,
      String token,
      long generationVersion,
      int offset) {}

  public record Batch(long library, EmbeddingProfile profile, List<String> texts) {}

  private final EmbeddingGenerationStore store;
  private final EmbeddingMigrationService migrations;
  private final ContentRepository content;
  private final AccountService accounts;
  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final Clock clock;

  public EmbeddingTargetJobs(
      EmbeddingGenerationStore store,
      EmbeddingMigrationService migrations,
      ContentRepository content,
      AccountService accounts,
      JdbcTemplate jdbc,
      AuditService audit,
      Clock clock) {
    this.store = store;
    this.migrations = migrations;
    this.content = content;
    this.accounts = accounts;
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
  }

  private Timestamp now() {
    return Timestamp.from(clock.instant());
  }

  private Job job(String actor, String id) {
    var g = store.get(actor, id);
    return jdbc.queryForObject(
        "SELECT state,version,attempts,error_code FROM embedding_target_job WHERE generation_id=?",
        (r, n) ->
            new Job(
                id,
                g.documentId(),
                g.targetVersion(),
                r.getString(1),
                r.getLong(2),
                g.version(),
                g.completedChunks(),
                g.totalChunks(),
                r.getInt(3),
                r.getString(4),
                g.appliedBuildId(),
                g.profile()),
        id);
  }

  public List<Job> list(String actor, long document) {
    return store.list(actor, document).stream()
        .filter(
            g ->
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM embedding_target_job WHERE generation_id=?",
                        Integer.class,
                        g.id())
                    == 1)
        .map(g -> job(actor, g.id()))
        .toList();
  }

  public Job submit(String actor, long document, long documentVersion, long targetVersion) {
    var source = content.metadata(document);
    var config = migrations.configuration(actor, source.libraryId());
    content.requireReadable(document, accounts.require(actor).id());
    content.requireWritable(source.libraryId());
    if (config.target().version() != targetVersion
        || targetVersion == 0
        || source.version() != documentVersion) throw ApiException.conflict();
    requireBuildApproval(config);
    for (var existing : list(actor, document)) {
      if (existing.targetVersion() == targetVersion
          && List.of("QUEUED", "RUNNING", "RETRY_WAIT").contains(existing.state())) return existing;
    }
    var g = store.create(actor, document, documentVersion, targetVersion);
    jdbc.update(
        "INSERT INTO"
            + " embedding_target_job(generation_id,document_id,library_id,actor,actor_auth_version,state,next_attempt_at,updated_at)"
            + " VALUES (?,?,?,?,?,'QUEUED',?,?)",
        g.id(),
        document,
        g.libraryId(),
        actor,
        accounts.require(actor).authVersion(),
        now(),
        now());
    audit.record(actor, "EMBEDDING_TARGET_QUEUED", "DOCUMENT", document);
    return job(actor, g.id());
  }

  public Job change(String actor, long document, String id, long version, boolean retry) {
    var current = job(actor, id);
    if (current.documentId() != document) throw ApiException.hidden();
    content.requireWritable(content.metadata(document).libraryId());
    if (current.version() != version) throw ApiException.conflict();
    if (retry) {
      if (!List.of("FAILED", "BLOCKED", "CANCELLED").contains(current.state()))
        throw ApiException.conflict();
      String original =
          jdbc.queryForObject(
              "SELECT actor FROM embedding_target_job WHERE generation_id=?", String.class, id);
      if (!actor.equals(original)) throw new ApiException(409, "请由原提交者重试，或清理候选后重新提交");
      requireBuildApproval(migrations.configuration(actor, content.metadata(document).libraryId()));
      store.plan(actor, id);
      jdbc.update(
          "UPDATE embedding_target_job SET"
              + " state='QUEUED',attempts=0,actor_auth_version=?,version=version+1,lease_token=NULL,lease_until=NULL,error_code=NULL,next_attempt_at=?,updated_at=?"
              + " WHERE generation_id=?",
          accounts.require(actor).authVersion(),
          now(),
          now(),
          id);
    } else {
      if (!List.of("QUEUED", "RUNNING", "RETRY_WAIT").contains(current.state()))
        throw ApiException.conflict();
      jdbc.update(
          "UPDATE embedding_target_job SET"
              + " state='CANCELLED',version=version+1,lease_token=NULL,lease_until=NULL,error_code=NULL,updated_at=?"
              + " WHERE generation_id=?",
          now(),
          id);
    }
    audit.record(
        actor,
        retry ? "EMBEDDING_TARGET_RETRIED" : "EMBEDDING_TARGET_CANCELLED",
        "DOCUMENT",
        document);
    return job(actor, id);
  }

  public void delete(String actor, long document, String id, long generationVersion) {
    var g = store.get(actor, id);
    if (g.documentId() != document) throw ApiException.hidden();
    var current = job(actor, id);
    if (List.of("QUEUED", "RUNNING", "RETRY_WAIT").contains(current.state()))
      throw new ApiException(409, "请先取消构建再清理候选");
    store.delete(actor, id, generationVersion);
  }

  public Lease claim() {
    var candidates =
        jdbc.queryForList(
            "SELECT generation_id,library_id FROM embedding_target_job WHERE (state IN"
                + " ('QUEUED','RETRY_WAIT') AND next_attempt_at<=?) OR (state='RUNNING' AND"
                + " lease_until<=?) ORDER BY next_attempt_at,generation_id LIMIT 20",
            now(),
            now());
    for (var candidate : candidates) {
      content.lock(((Number) candidate.get("library_id")).longValue());
      String id = (String) candidate.get("generation_id");
      var rows =
          jdbc.queryForList(
              "SELECT * FROM embedding_target_job WHERE generation_id=? FOR UPDATE", id);
      if (rows.isEmpty()) continue;
      var row = rows.getFirst();
      String state = (String) row.get("state");
      if (state.equals("RUNNING")
          ? ((Timestamp) row.get("lease_until")).after(now())
          : !List.of("QUEUED", "RETRY_WAIT").contains(state)
              || ((Timestamp) row.get("next_attempt_at")).after(now())) continue;
      String actor = (String) row.get("actor");
      int attempts = ((Number) row.get("attempts")).intValue();
      if (attempts >= 3) {
        terminal(id, "FAILED", "RETRY_EXHAUSTED");
        continue;
      }
      long auth = ((Number) row.get("actor_auth_version")).longValue();
      var g =
          jdbc.queryForMap(
              "SELECT version,completed_chunks FROM embedding_target_generation WHERE id=?", id);
      String token = UUID.randomUUID().toString();
      jdbc.update(
          "UPDATE embedding_target_job SET"
              + " state='RUNNING',version=version+1,attempts=attempts+1,lease_token=?,lease_until=?,updated_at=?"
              + " WHERE generation_id=?",
          token,
          Timestamp.from(clock.instant().plusSeconds(45)),
          now(),
          id);
      return new Lease(
          id,
          actor,
          auth,
          token,
          ((Number) g.get("version")).longValue(),
          ((Number) g.get("completed_chunks")).intValue());
    }
    return null;
  }

  private HybridAnswerRetrieval.BuildPlan valid(Lease lease) {
    var rows =
        jdbc.queryForList(
            "SELECT library_id FROM embedding_target_job WHERE generation_id=?", lease.id());
    if (rows.isEmpty()) return null;
    content.lock(((Number) rows.getFirst().get("library_id")).longValue());
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_job WHERE generation_id=? AND state='RUNNING'"
                + " AND lease_token=? AND lease_until>?",
            Integer.class,
            lease.id(),
            lease.token(),
            now())
        != 1) return null;
    if (accounts.require(lease.actor()).authVersion() != lease.authVersion())
      throw ApiException.forbidden();
    var generation = store.get(lease.actor(), lease.id());
    if (generation.version() != lease.generationVersion()
        || generation.completedChunks() != lease.offset()) throw ApiException.conflict();
    var config = migrations.configuration(lease.actor(), generation.libraryId());
    if (generation.targetVersion() != config.target().version()
        || !generation.profile().equals(config.target().profile())) throw ApiException.conflict();
    requireBuildApproval(config);
    return store.plan(lease.actor(), lease.id());
  }

  private void requireBuildApproval(EmbeddingMigrationService.Configuration config) {
    if (!config.targetBuildAvailable())
      throw new ApiException(
          409, config.targetBuildApproved() ? "请先核验当前目标模型的接口" : "部署端尚未批准此知识库使用该模型构建候选索引");
  }

  public Batch batch(Lease lease) {
    var plan = valid(lease);
    if (plan == null) return null;
    var texts =
        plan
            .passages()
            .subList(
                lease.offset(),
                Math.min(
                    plan.passages().size(),
                    lease.offset() + SiliconFlowEmbedding.candidateBatchSize(plan.profile())))
            .stream()
            .map(p -> p.quote())
            .toList();
    return new Batch(plan.libraryId(), plan.profile(), texts);
  }

  public boolean complete(Lease lease, List<float[]> vectors) {
    var plan = valid(lease);
    if (plan == null) return false;
    var g =
        store.append(
            lease.actor(),
            lease.id(),
            lease.generationVersion(),
            plan.profile(),
            lease.offset(),
            vectors);
    jdbc.update(
        "UPDATE embedding_target_job SET"
            + " state=?,version=version+1,attempts=0,lease_token=NULL,lease_until=NULL,error_code=NULL,next_attempt_at=?,updated_at=?"
            + " WHERE generation_id=?",
        g.state().equals("READY") ? "SUCCEEDED" : "QUEUED",
        now(),
        now(),
        lease.id());
    return true;
  }

  public void fail(Lease lease, boolean transientFailure) {
    var rows =
        jdbc.queryForList(
            "SELECT library_id FROM embedding_target_job WHERE generation_id=?", lease.id());
    if (rows.isEmpty()) return;
    content.lock(((Number) rows.getFirst().get("library_id")).longValue());
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_job WHERE generation_id=? AND state='RUNNING'"
                + " AND lease_token=?",
            Integer.class,
            lease.id(),
            lease.token())
        != 1) return;
    int attempts =
        jdbc.queryForObject(
            "SELECT attempts FROM embedding_target_job WHERE generation_id=?",
            Integer.class,
            lease.id());
    String state = transientFailure ? (attempts < 3 ? "RETRY_WAIT" : "FAILED") : "BLOCKED";
    jdbc.update(
        "UPDATE embedding_target_job SET"
            + " state=?,version=version+1,lease_token=NULL,lease_until=NULL,error_code=?,next_attempt_at=?,updated_at=?"
            + " WHERE generation_id=?",
        state,
        transientFailure ? "MODEL_UNAVAILABLE" : "SOURCE_CHANGED",
        Timestamp.from(clock.instant().plusSeconds(15L * attempts)),
        now(),
        lease.id());
  }

  private void terminal(String id, String state, String code) {
    jdbc.update(
        "UPDATE embedding_target_job SET"
            + " state=?,error_code=?,version=version+1,lease_token=NULL,lease_until=NULL,updated_at=?"
            + " WHERE generation_id=?",
        state,
        code,
        now(),
        id);
  }
}
