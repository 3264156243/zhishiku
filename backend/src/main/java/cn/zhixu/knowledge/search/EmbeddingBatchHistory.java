package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.identity.AccountService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** History stores only the original totals and links to the existing background jobs. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class EmbeddingBatchHistory {
  private static final int PAGE_SIZE = 10;
  private static final RowMapper<Header> HEADER =
      (row, index) ->
          new Header(
              row.getLong("id"),
              row.getLong("target_version"),
              row.getString("actor"),
              row.getInt("document_count"),
              row.getInt("chunk_count"),
              row.getTimestamp("created_at").toInstant());

  private record Header(
      long id, long targetVersion, String actor, int documents, int chunks, Instant createdAt) {}

  private record Job(
      String generation,
      long document,
      long version,
      String state,
      int completed,
      boolean applied) {}

  public record Entry(
      long id,
      long targetVersion,
      Instant createdAt,
      int documents,
      int chunks,
      int completedChunks,
      int pending,
      int ready,
      int applied,
      int failed,
      int blocked,
      int cancelled,
      int removed,
      String retryToken) {}

  public record Page(List<Entry> items, Long nextBefore) {}

  public record Retried(long id, int jobs) {}

  private final JdbcTemplate jdbc;
  private final EmbeddingMigrationService migrations;
  private final EmbeddingTargetJobs jobs;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;

  public EmbeddingBatchHistory(
      JdbcTemplate jdbc,
      EmbeddingMigrationService migrations,
      EmbeddingTargetJobs jobs,
      ContentRepository content,
      AccountService accounts,
      AuditService audit) {
    this.jdbc = jdbc;
    this.migrations = migrations;
    this.jobs = jobs;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
  }

  long record(
      String actor,
      long library,
      long targetVersion,
      int chunks,
      List<EmbeddingTargetJobs.Job> queued) {
    var key = new GeneratedKeyHolder();
    jdbc.update(
        connection -> {
          var statement =
              connection.prepareStatement(
                  "INSERT INTO"
                      + " embedding_library_batch(library_id,target_version,actor,document_count,chunk_count)"
                      + " VALUES(?,?,?,?,?)",
                  new String[] {"id"});
          statement.setLong(1, library);
          statement.setLong(2, targetVersion);
          statement.setString(3, actor);
          statement.setInt(4, queued.size());
          statement.setInt(5, chunks);
          return statement;
        },
        key);
    long id = Objects.requireNonNull(key.getKey()).longValue();
    for (var job : queued) {
      if (jdbc.update(
              "UPDATE embedding_target_job SET batch_id=? WHERE generation_id=?"
                  + " AND library_id=? AND batch_id IS NULL",
              id,
              job.generationId(),
              library)
          != 1) throw ApiException.conflict();
    }
    return id;
  }

  public Page list(String actor, long library, Long before) {
    var config = migrations.configuration(actor, library);
    var account = accounts.require(actor);
    var headers =
        before == null
            ? jdbc.query(
                "SELECT * FROM embedding_library_batch WHERE library_id=? ORDER BY id DESC LIMIT ?",
                HEADER,
                library,
                PAGE_SIZE + 1)
            : jdbc.query(
                "SELECT * FROM embedding_library_batch WHERE library_id=? AND id<? ORDER BY id DESC"
                    + " LIMIT ?",
                HEADER,
                library,
                before,
                PAGE_SIZE + 1);
    var visible = new HashSet<Long>();
    var entries = new ArrayList<Entry>();
    for (var header : headers.stream().limit(PAGE_SIZE).toList()) {
      var children = loadJobs(library, header.id());
      requireReadable(account.id(), visible, children);
      entries.add(entry(actor, account.authVersion(), config, header, children));
    }
    return new Page(
        List.copyOf(entries), headers.size() > PAGE_SIZE ? entries.getLast().id() : null);
  }

  public Retried retry(String actor, long library, long id, String token) {
    var config = migrations.configuration(actor, library);
    var account = accounts.require(actor);
    var headers =
        jdbc.query(
            "SELECT * FROM embedding_library_batch WHERE id=? AND library_id=?",
            HEADER,
            id,
            library);
    if (headers.isEmpty()) throw ApiException.hidden();
    var header = headers.getFirst();
    var children = loadJobs(library, id);
    requireReadable(account.id(), new HashSet<>(), children);
    var checked = entry(actor, account.authVersion(), config, header, children);
    if (checked.retryToken() == null
        || token == null
        || !MessageDigest.isEqual(
            checked.retryToken().getBytes(StandardCharsets.UTF_8),
            token.getBytes(StandardCharsets.UTF_8)))
      throw new ApiException(409, "批次状态或配置已变化，请重新载入");
    for (var child : children) {
      if (!child.state().equals("FAILED")) continue;
      int replacements =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM embedding_target_generation g JOIN embedding_target_job j ON"
                  + " j.generation_id=g.id WHERE g.document_id=? AND g.id<>? AND (j.state IN"
                  + " ('QUEUED','RUNNING','RETRY_WAIT') OR (g.target_version=? AND g.state='READY'"
                  + " AND g.applied_build_id IS NULL))",
              Integer.class,
              child.document(),
              child.generation(),
              header.targetVersion());
      if (replacements > 0) throw new ApiException(409, "失败任务已有其他候选在处理，请在单资料面板核对");
      jobs.change(actor, child.document(), child.generation(), child.version(), true);
    }
    audit.record(actor, "LIBRARY_EMBEDDING_BATCH_RETRIED", "LIBRARY", library);
    return new Retried(id, checked.failed());
  }

  private List<Job> loadJobs(long library, long batch) {
    return jdbc.query(
        "SELECT"
            + " j.generation_id,j.document_id,j.version,j.state,g.completed_chunks,g.applied_build_id"
            + " FROM embedding_target_job j JOIN embedding_target_generation g ON"
            + " g.id=j.generation_id WHERE j.library_id=? AND j.batch_id=? ORDER BY"
            + " j.document_id,j.generation_id",
        (row, index) ->
            new Job(
                row.getString(1),
                row.getLong(2),
                row.getLong(3),
                row.getString(4),
                row.getInt(5),
                row.getString(6) != null),
        library,
        batch);
  }

  private void requireReadable(long user, Set<Long> checked, List<Job> children) {
    for (var child : children)
      if (checked.add(child.document())) content.requireReadable(child.document(), user);
  }

  private Entry entry(
      String actor,
      long authorizationVersion,
      EmbeddingMigrationService.Configuration config,
      Header header,
      List<Job> children) {
    int completed = 0, pending = 0, ready = 0, applied = 0, failed = 0, blocked = 0, cancelled = 0;
    for (var child : children) {
      completed += child.completed();
      switch (child.state()) {
        case "QUEUED", "RUNNING", "RETRY_WAIT" -> pending++;
        case "SUCCEEDED" -> {
          if (child.applied()) applied++;
          else ready++;
        }
        case "FAILED" -> failed++;
        case "CANCELLED" -> cancelled++;
        default -> blocked++;
      }
    }
    boolean retryable =
        pending == 0
            && failed > 0
            && config.writable()
            && config.target().version() == header.targetVersion()
            && header.actor().equals(actor);
    return new Entry(
        header.id(),
        header.targetVersion(),
        header.createdAt(),
        header.documents(),
        header.chunks(),
        completed,
        pending,
        ready,
        applied,
        failed,
        blocked,
        cancelled,
        header.documents() - children.size(),
        retryable ? token(actor, authorizationVersion, header, children) : null);
  }

  private static String token(String actor, long version, Header header, List<Job> children) {
    String material =
        "embedding-batch-retry\n" + actor + "\n" + version + "\n" + header + "\n" + children;
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(material.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
