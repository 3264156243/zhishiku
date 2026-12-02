package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.storage.LocalObjectStore;
import java.sql.Timestamp;
import java.time.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class PurgeObjectCleanup {
  private final JdbcTemplate jdbc;
  private final LocalObjectStore storage;
  private final AuditService audit;
  private final Clock clock;

  public PurgeObjectCleanup(
      JdbcTemplate jdbc, LocalObjectStore storage, AuditService audit, Clock clock) {
    this.jdbc = jdbc;
    this.storage = storage;
    this.audit = audit;
    this.clock = clock;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public boolean next(Long document, boolean force) {
    // Excludes concurrent dumps and other reference-removing operations before touching the
    // filesystem.
    jdbc.queryForObject(
        "SELECT id FROM storage_snapshot_guard WHERE id=1 FOR UPDATE", Integer.class);
    var rows =
        jdbc.queryForList(
            "SELECT document_id,object_key,sha256,byte_size,attempts FROM purge_object_cleanup"
                + " WHERE state='PENDING' AND (? IS NULL OR document_id=?) AND (?=TRUE OR"
                + " next_attempt_at<=?) ORDER BY next_attempt_at,document_id,object_key LIMIT 1 FOR"
                + " UPDATE",
            document,
            document,
            force,
            Timestamp.from(Instant.now(clock)));
    if (rows.isEmpty()) return false;
    var row = rows.getFirst();
    long id = ((Number) row.get("document_id")).longValue();
    String key = (String) row.get("object_key");
    String code = null;
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_retention_hold WHERE document_id=? AND active=TRUE",
            Integer.class,
            id)
        > 0) code = "RETENTION_HOLD";
    else if (references(key) > 0) code = "REFERENCED";
    if (code == null) {
      try {
        boolean removed =
            storage.removeVerified(
                key, ((Number) row.get("byte_size")).longValue(), (String) row.get("sha256"));
        code = removed ? "DELETED" : "ALREADY_ABSENT";
      } catch (LocalObjectStore.UnverifiedObject failure) {
        code = "OBJECT_UNVERIFIED";
      } catch (RuntimeException failure) {
        code = "STORAGE_UNAVAILABLE";
      }
    }
    boolean done = code.equals("DELETED") || code.equals("ALREADY_ABSENT");
    int attempts = ((Number) row.get("attempts")).intValue() + 1;
    jdbc.update(
        "UPDATE purge_object_cleanup SET"
            + " state=?,attempts=?,last_code=?,next_attempt_at=?,completed_at=? WHERE document_id=?"
            + " AND object_key=?",
        done ? "DONE" : "PENDING",
        attempts,
        code,
        Timestamp.from(
            Instant.now(clock).plusSeconds(Math.min(3600, 30L << Math.min(attempts - 1, 7)))),
        done ? Timestamp.from(Instant.now(clock)) : null,
        id,
        key);
    audit.record(
        "storage-cleaner",
        done ? "PURGE_OBJECT_COMPLETED" : "PURGE_OBJECT_DEFERRED",
        "DOCUMENT",
        id);
    return true;
  }

  private int references(String key) {
    int count = 0;
    for (String table : new String[] {"knowledge_document", "document_revision", "upload_chunk"})
      count +=
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM " + table + " WHERE object_key=?", Integer.class, key);
    return count
        + jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_task WHERE source_object_key=?", Integer.class, key);
  }
}
