package cn.zhixu.knowledge.audit;

import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class AuditService {
  public record Event(
      long id, String actor, String action, String resourceType, String resourceId, Instant createdAt) {}

  private final JdbcTemplate jdbc;

  public AuditService(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public void record(String actor, String action, String type, Object id) {
    recordOn(jdbc, actor, action, type, id);
  }

  public void recordOn(
      JdbcTemplate connection, String actor, String action, String type, Object id) {
    connection.update(
        "INSERT INTO audit_event(actor,action,resource_type,resource_id) VALUES (?,?,?,?)",
        actor,
        action,
        type,
        String.valueOf(id));
  }

  public List<Event> recent() {
    return jdbc.query(
        "SELECT id,actor,action,resource_type,resource_id,created_at FROM audit_event ORDER BY id DESC LIMIT 100",
        (row, index) ->
            new Event(
                row.getLong("id"),
                row.getString("actor"),
                row.getString("action"),
                row.getString("resource_type"),
                row.getString("resource_id"),
                row.getTimestamp("created_at").toInstant()));
  }
}
