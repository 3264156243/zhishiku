package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RecycleReviewService {
  public record Review(
      long documentVersion,
      String title,
      String filename,
      Instant deletedAt,
      Instant restoreUntil,
      Instant serverTime,
      boolean restorable,
      String libraryState,
      long logicalBytes,
      int retainedVersions,
      int unfinishedVersions,
      int searchChunks,
      int retainedVectorChunks,
      int unfinishedTasks,
      RetentionHoldService.State hold) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final RetentionHoldService holds;
  private final Clock clock;
  private final int retentionDays;

  public RecycleReviewService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      RetentionHoldService holds,
      Clock clock,
      @Value("${knowledge.recycle-retention-days:30}") int retentionDays) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.holds = holds;
    this.clock = clock;
    this.retentionDays = retentionDays;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Review review(String actor, long document) {
    var initial = content.metadata(document);
    content.lock(initial.libraryId());
    var account = accounts.require(actor);
    content.requireGovernanceRead(document, account.id());
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_purge WHERE document_id=?", Integer.class, document)
        > 0) throw new ApiException(410, "资料已永久删除，请查看销毁记录");
    var current = content.metadata(document);
    if (current.deletedAt() == null) throw new ApiException(409, "资料已恢复，请刷新回收站");
    var now = Instant.now(clock);
    var until = current.deletedAt().plus(retentionDays, ChronoUnit.DAYS);
    String state =
        jdbc.queryForObject(
            "SELECT state FROM knowledge_library WHERE id=?", String.class, current.libraryId());
    long bytes =
        jdbc.queryForObject(
            "SELECT COALESCE(SUM(byte_size),0) FROM document_revision WHERE document_id=? AND"
                + " purged_at IS NULL",
            Long.class,
            document);
    if (count(
            "document_revision",
            " AND revision_number=? AND purged_at IS NULL",
            document,
            current.contentRevision())
        == 0) bytes += current.byteSize();
    return new Review(
        current.version(),
        current.title(),
        current.filename(),
        current.deletedAt(),
        until,
        now,
        "ACTIVE".equals(state) && !now.isAfter(until),
        state,
        bytes,
        count("document_revision", " AND purged_at IS NULL", document),
        count(
            "document_revision",
            " AND purged_at IS NULL AND state IN ('DRAFT','PENDING')",
            document),
        count("document_search_chunk", "", document),
        count("document_embedding_chunk", "", document),
        count("document_task", " AND state IN ('QUEUED','RUNNING','RETRY_WAIT')", document)
            + count(
                "embedding_job",
                " AND state IN ('QUEUED','RUNNING','RETRY_WAIT','PAUSED')",
                document),
        holds.load(document, false));
  }

  private int count(String table, String condition, Object... values) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM " + table + " WHERE document_id=?" + condition,
        Integer.class,
        values);
  }
}
