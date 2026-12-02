package cn.zhixu.knowledge.search;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Called under the library lock, in the same transaction as publication/fulltext updates. */
@Repository
public class EmbeddingJobRequests {
  private final JdbcTemplate jdbc;
  private final Clock clock;

  public EmbeddingJobRequests(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  public void onRebuild(long library, Long document) {
    var policies =
        jdbc.queryForList(
            "SELECT actor_id,version FROM embedding_update_policy WHERE library_id=? AND"
                + " enabled=TRUE",
            library);
    if (policies.isEmpty()) return;
    var policy = policies.getFirst();
    long actor = ((Number) policy.get("actor_id")).longValue();
    long version = ((Number) policy.get("version")).longValue();
    var users =
        jdbc.queryForList(
            "SELECT auth_version FROM app_user WHERE id=? AND enabled=TRUE AND"
                + " must_change_password=FALSE AND system_role='ADMIN'",
            Long.class,
            actor);
    if (users.isEmpty()) return;
    var candidates =
        jdbc.queryForList(
            "SELECT d.id,d.content_revision FROM knowledge_document d JOIN knowledge_library l ON"
                + " l.id=d.library_id WHERE d.library_id=? AND (? IS NULL OR d.id=?) AND"
                + " d.status='PUBLISHED' AND d.parse_state='READY' AND d.deleted_at IS NULL AND"
                + " l.state='ACTIVE' AND NOT EXISTS(SELECT 1 FROM document_purge p WHERE"
                + " p.document_id=d.id) AND NOT EXISTS(SELECT 1 FROM document_embedding_chunk e"
                + " WHERE e.document_id=d.id AND e.content_revision=d.content_revision)",
            library,
            document,
            document);
    for (var row : candidates) {
      long id = ((Number) row.get("id")).longValue();
      long revision = ((Number) row.get("content_revision")).longValue();
      var current =
          jdbc.queryForList(
              "SELECT content_revision,state FROM embedding_job WHERE document_id=? AND state IN"
                  + " ('QUEUED','RUNNING','RETRY_WAIT','PAUSED')",
              id);
      // A business rebuild may advance authorization/version without changing the body (restore).
      // Waiting tasks prepare a fresh snapshot when claimed; running snapshots must be fenced.
      if (!current.isEmpty()
          && ((Number) current.getFirst().get("content_revision")).longValue() == revision
          && !"RUNNING".equals(current.getFirst().get("state"))) continue;
      request(id, library, actor, users.getFirst(), revision, "AUTO", version);
    }
  }

  public void request(
      long document,
      long library,
      long actor,
      long authVersion,
      long revision,
      String source,
      Long policyVersion) {
    jdbc.update("DELETE FROM embedding_job_stage WHERE document_id=?", document);
    var now = Timestamp.from(clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    String run = UUID.randomUUID().toString();
    int updated =
        jdbc.update(
            "UPDATE embedding_job SET"
                + " actor_id=?,actor_auth_version=?,content_revision=?,run_id=?,source=?,policy_version=?,state='QUEUED',version=version+1,attempts=0,lease_token=NULL,lease_until=NULL,next_attempt_at=?,updated_at=?,result_chunks=0,error_code=NULL,plan_hash=NULL,total_chunks=0,completed_chunks=0"
                + " WHERE document_id=?",
            actor,
            authVersion,
            revision,
            run,
            source,
            policyVersion,
            now,
            now,
            document);
    if (updated == 0)
      jdbc.update(
          "INSERT INTO"
              + " embedding_job(document_id,library_id,actor_id,actor_auth_version,content_revision,run_id,source,policy_version,state,next_attempt_at,updated_at)"
              + " VALUES (?,?,?,?,?,?,?,?,'QUEUED',?,?)",
          document,
          library,
          actor,
          authVersion,
          revision,
          run,
          source,
          policyVersion,
          now,
          now);
  }
}
