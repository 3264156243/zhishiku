package cn.zhixu.knowledge.analytics;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Numeric operational metadata only. Never accept query, answer or conversation text. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class UsageMetricRecorder {
  private final JdbcTemplate jdbc;

  public UsageMetricRecorder(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public void search(long actor, long library, boolean zero, String key) {
    // The enclosing search already holds this library lock. Polls retain their first result.
    if (key != null
        && jdbc.queryForObject(
                "SELECT COUNT(*) FROM usage_metric WHERE actor_id=? AND library_id=? AND"
                    + " telemetry_key=?",
                Long.class,
                actor,
                library,
                key)
            > 0) return;
    jdbc.update(
        "INSERT INTO usage_metric(library_id,actor_id,kind,zero_result,telemetry_key) VALUES"
            + " (?,?,'SEARCH',?,?)",
        library,
        actor,
        zero,
        key);
  }

  public void question(long actor, long library, long turn, boolean withEvidence) {
    jdbc.update(
        "INSERT INTO usage_metric(library_id,actor_id,kind,zero_result,with_evidence,turn_id)"
            + " VALUES (?,?,'QUESTION',?,?,?)",
        library,
        actor,
        !withEvidence,
        withEvidence,
        turn);
  }
}
