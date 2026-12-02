package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.identity.AccountService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class EmbeddingJobService {
  public record Policy(boolean enabled, long version) {}

  public record Job(
      long documentId,
      String title,
      String runId,
      String source,
      String state,
      long version,
      int attempts,
      int maxAttempts,
      Instant nextAttemptAt,
      Instant updatedAt,
      int resultChunks,
      int totalChunks,
      int completedChunks,
      String errorCode) {}

  public record Lease(
      long documentId,
      long libraryId,
      String runId,
      String token,
      HybridAnswerRetrieval.BuildPlan plan) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final HybridAnswerRetrieval retrieval;
  private final EmbeddingJobRequests requests;
  private final Clock clock;
  private final com.fasterxml.jackson.databind.ObjectMapper mapper;

  public EmbeddingJobService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      AuditService audit,
      HybridAnswerRetrieval retrieval,
      EmbeddingJobRequests requests,
      Clock clock,
      com.fasterxml.jackson.databind.ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
    this.retrieval = retrieval;
    this.requests = requests;
    this.clock = clock;
    this.mapper = mapper;
  }

  private void libraryAccess(String actor, long library, boolean manage) {
    accounts.requireAdmin(actor);
    if (retrieval.status(actor).testLibraries().stream().noneMatch(l -> l.id() == library))
      throw ApiException.hidden();
    long user = accounts.require(actor).id();
    if (manage && !content.canManage(library, user)) throw ApiException.forbidden();
  }

  public Policy policy(String actor, long library) {
    libraryAccess(actor, library, false);
    return readPolicy(library);
  }

  private Policy readPolicy(long library) {
    var rows =
        jdbc.query(
            "SELECT enabled,version FROM embedding_update_policy WHERE library_id=?",
            (r, i) -> new Policy(r.getBoolean(1), r.getLong(2)),
            library);
    return rows.isEmpty() ? new Policy(false, 0) : rows.getFirst();
  }

  public Policy policy(String actor, long library, boolean enabled, long version) {
    content.lock(library);
    libraryAccess(actor, library, true);
    content.requireWritable(library);
    if (readPolicy(library).version() != version) throw ApiException.conflict();
    long user = accounts.require(actor).id();
    if (jdbc.update(
            "UPDATE embedding_update_policy SET actor_id=?,enabled=?,version=version+1 WHERE"
                + " library_id=?",
            user,
            enabled,
            library)
        == 0)
      jdbc.update(
          "INSERT INTO embedding_update_policy(library_id,actor_id,enabled,version) VALUES"
              + " (?,?,?,1)",
          library,
          user,
          enabled);
    jdbc.update(
        "DELETE FROM embedding_job_stage WHERE document_id IN (SELECT document_id FROM"
            + " embedding_job WHERE library_id=? AND source='AUTO' AND state IN"
            + " ('QUEUED','RUNNING','RETRY_WAIT','PAUSED'))",
        library);
    // Any policy change fences all previous automatic work. No implicit historical backfill.
    jdbc.update(
        "UPDATE embedding_job SET"
            + " state='CANCELLED',version=version+1,lease_token=NULL,lease_until=NULL,error_code='POLICY_CHANGED',completed_chunks=0,updated_at=?"
            + " WHERE library_id=? AND source='AUTO' AND state IN"
            + " ('QUEUED','RUNNING','RETRY_WAIT','PAUSED')",
        now(),
        library);
    audit.record(
        actor, enabled ? "EMBEDDING_AUTO_ENABLED" : "EMBEDDING_AUTO_DISABLED", "LIBRARY", library);
    return readPolicy(library);
  }

  public Job enqueue(String actor, long document, HybridAnswerRetrieval.IndexChange expected) {
    var plan = retrieval.prepareBuild(actor, document, expected);
    content.requireWritable(plan.libraryId());
    var active =
        jdbc.queryForList(
            "SELECT content_revision FROM embedding_job WHERE document_id=? AND state IN"
                + " ('QUEUED','RUNNING','RETRY_WAIT','PAUSED')",
            Long.class,
            document);
    if (active.isEmpty() || active.getFirst() != plan.contentRevision()) {
      var user = accounts.require(actor);
      requests.request(
          document,
          plan.libraryId(),
          user.id(),
          user.authVersion(),
          plan.contentRevision(),
          "MANUAL",
          null);
      audit.record(actor, "EMBEDDING_JOB_QUEUED", "DOCUMENT", document);
    }
    return job(document);
  }

  public List<Job> list(String actor, long library) {
    libraryAccess(actor, library, false);
    long user = accounts.require(actor).id();
    var ids =
        jdbc.queryForList(
            "SELECT document_id FROM embedding_job WHERE library_id=? ORDER BY updated_at"
                + " DESC,document_id DESC LIMIT 100",
            Long.class,
            library);
    var result = new ArrayList<Job>();
    for (long id : ids) {
      try {
        content.requireReadable(id, user);
        result.add(job(id));
      } catch (ApiException unavailable) {
        if (unavailable.status != 404) throw unavailable;
      }
    }
    return result;
  }

  private Job job(long document) {
    var rows =
        jdbc.query(
            "SELECT j.*,d.title FROM embedding_job j JOIN knowledge_document d ON"
                + " d.id=j.document_id WHERE j.document_id=?",
            (r, i) ->
                new Job(
                    r.getLong("document_id"),
                    r.getString("title"),
                    r.getString("run_id"),
                    r.getString("source"),
                    r.getString("state"),
                    r.getLong("version"),
                    r.getInt("attempts"),
                    4,
                    r.getTimestamp("next_attempt_at").toInstant(),
                    r.getTimestamp("updated_at").toInstant(),
                    r.getInt("result_chunks"),
                    r.getInt("total_chunks"),
                    r.getInt("completed_chunks"),
                    r.getString("error_code")),
            document);
    if (rows.isEmpty()) throw ApiException.hidden();
    return rows.getFirst();
  }

  public Job change(String actor, long document, long version, boolean retry) {
    var metadata = content.metadata(document);
    content.lock(metadata.libraryId());
    libraryAccess(actor, metadata.libraryId(), false);
    content.requireReadable(document, accounts.require(actor).id());
    var current = job(document);
    if (current.version() != version) throw ApiException.conflict();
    if (retry) {
      if (!List.of("FAILED", "BLOCKED", "CANCELLED").contains(current.state()))
        throw ApiException.conflict();
      return enqueue(actor, document, null);
    }
    if (!List.of("QUEUED", "RUNNING", "RETRY_WAIT", "PAUSED").contains(current.state()))
      throw ApiException.conflict();
    jdbc.update("DELETE FROM embedding_job_stage WHERE document_id=?", document);
    jdbc.update(
        "UPDATE embedding_job SET"
            + " state='CANCELLED',version=version+1,lease_token=NULL,lease_until=NULL,error_code=NULL,completed_chunks=0,updated_at=?"
            + " WHERE document_id=?",
        now(),
        document);
    audit.record(actor, "EMBEDDING_JOB_CANCELLED", "DOCUMENT", document);
    return job(document);
  }

  public Lease claim() {
    var instant = now();
    var candidates =
        jdbc.queryForList(
            "SELECT document_id,library_id FROM embedding_job WHERE (state IN"
                + " ('QUEUED','RETRY_WAIT','PAUSED') AND next_attempt_at<=?) OR (state='RUNNING'"
                + " AND lease_until<=?) ORDER BY next_attempt_at,document_id LIMIT 20",
            instant,
            instant);
    for (var candidate : candidates) {
      long library = ((Number) candidate.get("library_id")).longValue();
      long document = ((Number) candidate.get("document_id")).longValue();
      content.lock(library);
      var rows =
          jdbc.queryForList(
              "SELECT j.*,u.username FROM embedding_job j JOIN app_user u ON u.id=j.actor_id WHERE"
                  + " j.document_id=? FOR UPDATE",
              document);
      if (rows.isEmpty()) continue;
      var row = rows.getFirst();
      String state = (String) row.get("state");
      boolean expired =
          state.equals("RUNNING") && ((Timestamp) row.get("lease_until")).compareTo(instant) <= 0;
      if (!expired
          && (!List.of("QUEUED", "RETRY_WAIT", "PAUSED").contains(state)
              || ((Timestamp) row.get("next_attempt_at")).compareTo(instant) > 0)) continue;
      if ("ARCHIVED"
          .equals(
              jdbc.queryForObject(
                  "SELECT state FROM knowledge_library WHERE id=?", String.class, library))) {
        jdbc.update(
            "UPDATE embedding_job SET"
                + " state='PAUSED',lease_token=NULL,lease_until=NULL,version=version+1,next_attempt_at=?,updated_at=?"
                + " WHERE document_id=?",
            Timestamp.from(clock.instant().plusSeconds(30)),
            instant,
            document);
        continue;
      }
      if (((Number) row.get("attempts")).intValue() >= 4) {
        terminal(document, "FAILED", "LEASE_EXHAUSTED");
        continue;
      }
      try {
        if (!approved(row)) throw ApiException.conflict();
        String actor = (String) row.get("username");
        var account = accounts.require(actor);
        if (account.authVersion() != ((Number) row.get("actor_auth_version")).longValue())
          throw ApiException.hidden();
        var plan = retrieval.prepareBuild(actor, document, null);
        if (plan.contentRevision() != ((Number) row.get("content_revision")).longValue())
          throw ApiException.conflict();
        String hash = planHash(plan);
        if (!hash.equals(row.get("plan_hash"))) {
          jdbc.update("DELETE FROM embedding_job_stage WHERE document_id=?", document);
          jdbc.update(
              "UPDATE embedding_job SET plan_hash=?,total_chunks=?,completed_chunks=0 WHERE"
                  + " document_id=?",
              hash,
              plan.passages().size(),
              document);
        }
        String token = UUID.randomUUID().toString();
        jdbc.update(
            "UPDATE embedding_job SET"
                + " state='RUNNING',attempts=attempts+1,version=version+1,lease_token=?,lease_until=?,updated_at=?,error_code=NULL"
                + " WHERE document_id=?",
            token,
            Timestamp.from(clock.instant().plusSeconds(60)),
            instant,
            document);
        return new Lease(document, library, (String) row.get("run_id"), token, plan);
      } catch (ApiException blocked) {
        terminal(document, "BLOCKED", "SOURCE_UNAVAILABLE");
      }
    }
    return null;
  }

  private boolean approved(java.util.Map<String, Object> row) {
    if (!"AUTO".equals(row.get("source"))) return true;
    if (!content.canManage(
        ((Number) row.get("library_id")).longValue(), ((Number) row.get("actor_id")).longValue()))
      return false;
    var policy = readPolicy(((Number) row.get("library_id")).longValue());
    return policy.enabled()
        && Objects.equals(policy.version(), ((Number) row.get("policy_version")).longValue());
  }

  private boolean owns(Lease lease) {
    content.lock(lease.libraryId());
    var rows =
        jdbc.queryForList(
            "SELECT * FROM embedding_job WHERE document_id=? FOR UPDATE", lease.documentId());
    if (rows.isEmpty()) return false;
    var row = rows.getFirst();
    return "RUNNING".equals(row.get("state"))
        && lease.runId().equals(row.get("run_id"))
        && lease.token().equals(row.get("lease_token"))
        && ((Timestamp) row.get("lease_until")).toInstant().isAfter(clock.instant())
        && approved(row);
  }

  private String planHash(HybridAnswerRetrieval.BuildPlan plan) {
    try {
      return java.util.HexFormat.of()
          .formatHex(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(mapper.writeValueAsBytes(plan)));
    } catch (java.security.NoSuchAlgorithmException
        | com.fasterxml.jackson.core.JsonProcessingException impossible) {
      throw new IllegalStateException("Cannot fingerprint index snapshot", impossible);
    }
  }

  /** Short-transaction check before every external batch; no transaction crosses the HTTP call. */
  public int progress(Lease lease) {
    if (!owns(lease)) return -1;
    retrieval.validateBuild(lease.plan());
    jdbc.update(
        "UPDATE embedding_job SET lease_until=? WHERE document_id=?",
        Timestamp.from(clock.instant().plusSeconds(60)),
        lease.documentId());
    return jdbc.queryForObject(
        "SELECT completed_chunks FROM embedding_job WHERE document_id=?",
        Integer.class,
        lease.documentId());
  }

  public boolean stage(Lease lease, int offset, List<float[]> vectors) {
    if (!owns(lease)) return false;
    retrieval.validateBuild(lease.plan());
    int completed =
        jdbc.queryForObject(
            "SELECT completed_chunks FROM embedding_job WHERE document_id=?",
            Integer.class,
            lease.documentId());
    int count =
        Math.min(
            cn.zhixu.knowledge.model.SiliconFlowEmbedding.MAX_BATCH,
            lease.plan().passages().size() - offset);
    if (offset != completed || count < 1) throw ApiException.conflict();
    HybridAnswerRetrieval.validateVectors(vectors, count);
    for (int i = 0; i < count; i++) {
      var bytes =
          java.nio.ByteBuffer.allocate(
              cn.zhixu.knowledge.model.SiliconFlowEmbedding.DIMENSIONS * Float.BYTES);
      for (float value : vectors.get(i)) bytes.putFloat(value);
      jdbc.update(
          "INSERT INTO embedding_job_stage(document_id,run_id,chunk_number,embedding) VALUES"
              + " (?,?,?,?)",
          lease.documentId(),
          lease.runId(),
          offset + i,
          bytes.array());
    }
    jdbc.update(
        "UPDATE embedding_job SET completed_chunks=?,version=version+1,lease_until=?,updated_at=?"
            + " WHERE document_id=?",
        offset + count,
        Timestamp.from(clock.instant().plusSeconds(60)),
        now(),
        lease.documentId());
    return true;
  }

  public boolean publishStaged(Lease lease) {
    if (!owns(lease)) return false;
    var rows =
        jdbc.queryForList(
            "SELECT chunk_number,embedding FROM embedding_job_stage WHERE document_id=? AND"
                + " run_id=? ORDER BY chunk_number",
            lease.documentId(),
            lease.runId());
    if (rows.size() != lease.plan().passages().size()) throw ApiException.conflict();
    var vectors = new ArrayList<float[]>();
    for (int i = 0; i < rows.size(); i++) {
      var row = rows.get(i);
      if (((Number) row.get("chunk_number")).intValue() != i) throw ApiException.conflict();
      byte[] data = (byte[]) row.get("embedding");
      if (data.length != cn.zhixu.knowledge.model.SiliconFlowEmbedding.DIMENSIONS * Float.BYTES)
        throw ApiException.conflict();
      var vector = new float[cn.zhixu.knowledge.model.SiliconFlowEmbedding.DIMENSIONS];
      var buffer = java.nio.ByteBuffer.wrap(data);
      for (int j = 0; j < vector.length; j++) vector[j] = buffer.getFloat();
      vectors.add(vector);
    }
    return succeed(lease, vectors);
  }

  public boolean succeed(Lease lease, List<float[]> vectors) {
    if (!owns(lease)) return false;
    var indexed = retrieval.publishBuild(lease.plan(), vectors);
    jdbc.update(
        "UPDATE embedding_job SET"
            + " state='SUCCEEDED',version=version+1,lease_token=NULL,lease_until=NULL,result_chunks=?,completed_chunks=total_chunks,error_code=NULL,updated_at=?"
            + " WHERE document_id=?",
        indexed.indexedChunks(),
        now(),
        lease.documentId());
    jdbc.update("DELETE FROM embedding_job_stage WHERE document_id=?", lease.documentId());
    return true;
  }

  public void fail(Lease lease, boolean transientFailure) {
    if (!owns(lease)) return;
    if ("ARCHIVED"
        .equals(
            jdbc.queryForObject(
                "SELECT state FROM knowledge_library WHERE id=?",
                String.class,
                lease.libraryId()))) {
      jdbc.update(
          "UPDATE embedding_job SET"
              + " state='PAUSED',version=version+1,lease_token=NULL,lease_until=NULL,error_code=NULL,next_attempt_at=?,updated_at=?"
              + " WHERE document_id=?",
          Timestamp.from(clock.instant().plusSeconds(30)),
          now(),
          lease.documentId());
      return;
    }
    int attempts = job(lease.documentId()).attempts();
    if (!transientFailure) terminal(lease.documentId(), "BLOCKED", "SOURCE_UNAVAILABLE");
    else if (attempts >= 4) terminal(lease.documentId(), "FAILED", "MODEL_UNAVAILABLE");
    else
      jdbc.update(
          "UPDATE embedding_job SET"
              + " state='RETRY_WAIT',version=version+1,lease_token=NULL,lease_until=NULL,error_code='MODEL_UNAVAILABLE',next_attempt_at=?,updated_at=?"
              + " WHERE document_id=?",
          Timestamp.from(clock.instant().plusSeconds(5L * (1L << (attempts - 1)))),
          now(),
          lease.documentId());
  }

  private void terminal(long id, String state, String code) {
    if (state.equals("BLOCKED")) {
      jdbc.update("DELETE FROM embedding_job_stage WHERE document_id=?", id);
      jdbc.update("UPDATE embedding_job SET completed_chunks=0 WHERE document_id=?", id);
    }
    jdbc.update(
        "UPDATE embedding_job SET"
            + " state=?,version=version+1,lease_token=NULL,lease_until=NULL,error_code=?,updated_at=?"
            + " WHERE document_id=?",
        state,
        code,
        now(),
        id);
  }

  private Timestamp now() {
    return Timestamp.from(clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
  }
}
