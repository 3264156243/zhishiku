package cn.zhixu.knowledge.integration;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.content.RevisionService;
import cn.zhixu.knowledge.identity.AccountService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Semaphore;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ConnectorService {
  public record Result(
      long cursor,
      int created,
      int revised,
      int deleted,
      int skipped,
      Instant completedAt,
      boolean replay) {}

  public record Status(
      boolean configured, Long libraryId, String sourceId, boolean active, Result lastBatch) {}

  public enum RunOutcome {
    SUCCEEDED,
    REPLAYED,
    FAILED
  }

  public enum FailureCode {
    SOURCE_INVALID,
    SOURCE_UNAVAILABLE,
    BATCH_REJECTED,
    SERVICE_ERROR
  }

  public record Run(
      long id,
      String actor,
      RunOutcome outcome,
      Long cursor,
      int created,
      int revised,
      int deleted,
      int skipped,
      FailureCode failureCode,
      Instant startedAt,
      Instant finishedAt) {}

  public record History(List<Run> runs, Long nextBefore, Run activeFailure) {}

  private static final String RUNS =
      "SELECT * FROM connector_run WHERE library_id=? AND source_id=?";

  private record Cursor(String sourceId, String digest, Result result) {}

  private record Item(Long documentId, String digest, boolean tombstone) {}

  private enum Outcome {
    CREATED,
    REVISED,
    DELETED,
    SKIPPED
  }

  private final LocalConnectorSource source;
  private final ContentRepository repository;
  private final ContentService content;
  private final RevisionService revisions;
  private final GovernanceService governance;
  private final AccountService accounts;
  private final AuditService audit;
  private final WebhookService webhooks;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final TransactionTemplate transaction;
  private final TransactionTemplate failureTransaction;
  private final Semaphore running = new Semaphore(1);

  public ConnectorService(
      LocalConnectorSource source,
      ContentRepository repository,
      ContentService content,
      RevisionService revisions,
      GovernanceService governance,
      AccountService accounts,
      AuditService audit,
      WebhookService webhooks,
      JdbcTemplate jdbc,
      PlatformTransactionManager manager,
      Clock clock) {
    this.source = source;
    this.repository = repository;
    this.content = content;
    this.revisions = revisions;
    this.governance = governance;
    this.accounts = accounts;
    this.audit = audit;
    this.webhooks = webhooks;
    this.jdbc = jdbc;
    this.clock = clock;
    this.transaction = new TransactionTemplate(manager);
    this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.failureTransaction = new TransactionTemplate(manager);
    this.failureTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.failureTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  private long authorize(String actor) {
    var account = accounts.require(actor);
    if (!"ADMIN".equals(account.systemRole()) || account.mustChangePassword())
      throw ApiException.forbidden();
    if (source.configured()
        && !repository.permissions(source.library(), account.id()).contains("MANAGE"))
      throw ApiException.forbidden();
    return account.id();
  }

  private Cursor cursor() {
    return jdbc
        .query(
            """
            SELECT source_id,batch_digest,cursor_number,created_count,revised_count,deleted_count,skipped_count,completed_at
            FROM connector_cursor WHERE library_id=?
            """,
            (row, n) ->
                new Cursor(
                    row.getString(1),
                    row.getString(2),
                    new Result(
                        row.getLong(3),
                        row.getInt(4),
                        row.getInt(5),
                        row.getInt(6),
                        row.getInt(7),
                        row.getTimestamp(8).toInstant(),
                        false)),
            source.library())
        .stream()
        .findFirst()
        .orElse(null);
  }

  public Status status(String actor) {
    authorize(actor);
    if (!source.configured()) return new Status(false, null, null, false, null);
    var cursor = cursor();
    boolean bindingMatches = cursor == null || cursor.sourceId().equals(source.sourceId());
    boolean active =
        bindingMatches
            && jdbc.queryForObject(
                    "SELECT COUNT(*) FROM knowledge_library WHERE id=? AND state='ACTIVE'",
                    Long.class,
                    source.library())
                == 1;
    return new Status(
        true,
        source.library(),
        source.sourceId(),
        active,
        bindingMatches && cursor != null ? cursor.result() : null);
  }

  public History history(String actor, int limit, Long before) {
    authorize(actor);
    if (limit < 1 || limit > 50 || (before != null && before < 1))
      throw new ApiException(400, "同步记录分页参数有误");
    if (!source.configured()) return new History(List.of(), null, null);
    return transaction.execute(
        ignored -> {
          repository.lock(source.library());
          authorize(actor);
          var current = cursor();
          if (current != null && !current.sourceId().equals(source.sourceId()))
            return new History(List.of(), null, null);
          var rows =
              before == null
                  ? jdbc.query(
                      RUNS + " ORDER BY id DESC LIMIT ?",
                      this::runRow,
                      source.library(),
                      source.sourceId(),
                      limit + 1)
                  : jdbc.query(
                      RUNS + " AND id<? ORDER BY id DESC LIMIT ?",
                      this::runRow,
                      source.library(),
                      source.sourceId(),
                      before,
                      limit + 1);
          Long next = rows.size() > limit ? rows.get(limit - 1).id() : null;
          return new History(
              List.copyOf(rows.subList(0, Math.min(limit, rows.size()))), next, activeFailure());
        });
  }

  private Run runRow(ResultSet row, int index) throws SQLException {
    var failure = row.getString("failure_code");
    return new Run(
        row.getLong("id"),
        row.getString("actor"),
        RunOutcome.valueOf(row.getString("outcome")),
        row.getObject("cursor_number", Long.class),
        row.getInt("created_count"),
        row.getInt("revised_count"),
        row.getInt("deleted_count"),
        row.getInt("skipped_count"),
        failure == null ? null : FailureCode.valueOf(failure),
        row.getTimestamp("started_at").toInstant(),
        row.getTimestamp("finished_at").toInstant());
  }

  private Run activeFailure() {
    return jdbc
        .query(
            RUNS + " AND outcome<>'REPLAYED' ORDER BY id DESC LIMIT 1",
            this::runRow,
            source.library(),
            source.sourceId())
        .stream()
        .filter(run -> run.outcome() == RunOutcome.FAILED)
        .findFirst()
        .orElse(null);
  }

  /** One notification per unresolved batch failure, even across retries and replays. */
  public Long pendingFailureId(String actor) {
    if (!source.configured()) return null;
    try {
      authorize(actor);
    } catch (ApiException exception) {
      if (exception.status == 403 || exception.status == 404) return null;
      throw exception;
    }
    var current = cursor();
    if (current != null && !current.sourceId().equals(source.sourceId())) return null;
    return jdbc.queryForObject(
        """
        SELECT MIN(id) FROM connector_run
        WHERE library_id=? AND source_id=? AND outcome='FAILED'
          AND id>(SELECT COALESCE(MAX(id),0) FROM connector_run
                  WHERE library_id=? AND source_id=? AND outcome='SUCCEEDED')
        """,
        Long.class,
        source.library(),
        source.sourceId(),
        source.library(),
        source.sourceId());
  }

  private void recordRun(
      String actor,
      Instant start,
      RunOutcome outcome,
      Long cursor,
      Result applied,
      FailureCode reason) {
    jdbc.update(
        """
        INSERT INTO connector_run(library_id,source_id,actor,outcome,cursor_number,created_count,
            revised_count,deleted_count,skipped_count,failure_code,started_at,finished_at)
        VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
        """,
        source.library(),
        source.sourceId(),
        actor,
        outcome.name(),
        cursor,
        applied == null ? 0 : applied.created(),
        applied == null ? 0 : applied.revised(),
        applied == null ? 0 : applied.deleted(),
        applied == null ? 0 : applied.skipped(),
        reason == null ? null : reason.name(),
        Timestamp.from(start),
        Timestamp.from(clock.instant()));
  }

  private void recordFailure(
      String actor, Instant start, Long attemptedCursor, FailureCode reason) {
    try {
      failureTransaction.executeWithoutResult(
          ignored -> {
            repository.lock(source.library());
            authorize(actor);
            var current = cursor();
            if (current != null && !current.sourceId().equals(source.sourceId())) return;
            boolean newFailure = activeFailure() == null;
            recordRun(actor, start, RunOutcome.FAILED, attemptedCursor, null, reason);
            audit.record(actor, "CONNECTOR_SYNC_FAILED", "LIBRARY", source.library());
            if (newFailure) webhooks.enqueueSyncFailed(source.library());
          });
    } catch (ApiException | DataAccessException | TransactionException loggingFailure) {
      LoggerFactory.getLogger(ConnectorService.class)
          .warn("Unable to persist connector failure record; library={}", source.library());
    }
  }

  public Result sync(String actor) {
    authorize(actor);
    if (!source.configured()) throw new ApiException(409, "请先完成服务端数据源配置");
    if (!running.tryAcquire()) throw new ApiException(409, "当前已有同步请求正在处理");
    Instant start = clock.instant();
    LocalConnectorSource.Batch batch = null;
    try {
      batch = source.read();
      var parsed = batch;
      return transaction.execute(
          ignored -> {
            var result = apply(actor, parsed);
            recordRun(
                actor,
                start,
                result.replay() ? RunOutcome.REPLAYED : RunOutcome.SUCCEEDED,
                result.cursor(),
                result.replay() ? null : result,
                null);
            return result;
          });
    } catch (ApiException failure) {
      FailureCode reason =
          batch != null
              ? FailureCode.BATCH_REJECTED
              : failure.status == 422 ? FailureCode.SOURCE_UNAVAILABLE : FailureCode.SOURCE_INVALID;
      recordFailure(actor, start, batch == null ? null : batch.after(), reason);
      throw failure;
    } catch (DataAccessException | TransactionException failure) {
      recordFailure(actor, start, batch == null ? null : batch.after(), FailureCode.SERVICE_ERROR);
      throw failure;
    } finally {
      running.release();
    }
  }

  private Result apply(String actor, LocalConnectorSource.Batch batch) {
    long library = source.library();
    repository.lock(library);
    long user = authorize(actor);
    repository.requireWritable(library);
    var cursor = cursor();
    if (cursor != null && !cursor.sourceId().equals(source.sourceId()))
      throw new ApiException(409, "该知识库已绑定其他数据源，请由部署人员核对配置");
    long current = cursor == null ? 0 : cursor.result().cursor();
    if (cursor != null && batch.after() == current && batch.digest().equals(cursor.digest())) {
      var previous = cursor.result();
      return new Result(
          current,
          previous.created(),
          previous.revised(),
          previous.deleted(),
          previous.skipped(),
          previous.completedAt(),
          true);
    }
    if (batch.before() != current) throw new ApiException(409, "增量游标不连续，或已处理批次的清单发生变化");

    int[] counts = new int[Outcome.values().length];
    for (var change : batch.changes())
      counts[applyChange(actor, user, batch.after(), change).ordinal()]++;
    if (cursor == null) {
      jdbc.update(
          """
          INSERT INTO connector_cursor(library_id,source_id,cursor_number,batch_digest,created_count,
              revised_count,deleted_count,skipped_count) VALUES (?,?,?,?,?,?,?,?)
          """,
          library,
          source.sourceId(),
          batch.after(),
          batch.digest(),
          counts[0],
          counts[1],
          counts[2],
          counts[3]);
    } else {
      jdbc.update(
          """
          UPDATE connector_cursor SET cursor_number=?,batch_digest=?,created_count=?,revised_count=?,
              deleted_count=?,skipped_count=?,completed_at=CURRENT_TIMESTAMP(6) WHERE library_id=?
          """,
          batch.after(),
          batch.digest(),
          counts[0],
          counts[1],
          counts[2],
          counts[3],
          library);
    }
    audit.record(actor, "CONNECTOR_SYNC_COMPLETED", "LIBRARY", library);
    webhooks.enqueueSync(library);
    return cursor().result();
  }

  private Outcome applyChange(
      String actor, long user, long cursor, LocalConnectorSource.Change change) {
    long library = source.library();
    var item =
        jdbc
            .query(
                "SELECT document_id,source_hash,tombstone FROM connector_item WHERE library_id=?"
                    + " AND source_item=?",
                (row, n) ->
                    new Item(row.getObject(1, Long.class), row.getString(2), row.getBoolean(3)),
                library,
                change.id())
            .stream()
            .findFirst()
            .orElse(null);
    if (item == null) {
      Long document =
          change.deletion()
              ? null
              : content.upload(actor, library, change.filename(), change.bytes());
      jdbc.update(
          """
          INSERT INTO connector_item(library_id,source_item,document_id,source_cursor,source_hash,tombstone)
          VALUES (?,?,?,?,?,?)
          """,
          library,
          change.id(),
          document,
          cursor,
          change.hash(),
          change.deletion());
      return document == null ? Outcome.SKIPPED : Outcome.CREATED;
    }

    if (item.tombstone() || item.documentId() == null) return Outcome.SKIPPED;
    var doc = repository.metadata(item.documentId());
    if (doc.libraryId() != library) throw ApiException.hidden();
    if (doc.deletedAt() != null) {
      if (change.deletion()) advanceItem(change, cursor);
      return Outcome.SKIPPED;
    }
    repository.requireReadable(doc.id(), user);
    if (change.deletion()) {
      governance.deleteDocument(actor, doc.id(), doc.version());
      advanceItem(change, cursor);
      return Outcome.DELETED;
    }
    if (change.hash().equals(item.digest())) {
      advanceItem(change, cursor);
      return Outcome.SKIPPED;
    }
    revisions.create(
        actor,
        doc.id(),
        doc.version(),
        change.filename(),
        change.bytes(),
        "来源同步 " + source.sourceId() + " / " + change.id() + " / " + cursor);
    advanceItem(change, cursor);
    return Outcome.REVISED;
  }

  private void advanceItem(LocalConnectorSource.Change change, long cursor) {
    jdbc.update(
        """
        UPDATE connector_item SET source_cursor=?,source_hash=?,tombstone=? WHERE library_id=? AND source_item=?
        """,
        cursor,
        change.hash(),
        change.deletion(),
        source.library(),
        change.id());
  }
}
