package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class KnowledgeGapService {
  public record Gap(
      long id,
      String summary,
      String description,
      String status,
      String decision,
      long version,
      Instant createdAt,
      Instant updatedAt) {}

  public record Page(List<Gap> items, Long nextBefore) {}

  private static final String SELECT =
      "SELECT id,summary,description,status,decision,version,created_at,updated_at FROM"
          + " knowledge_gap WHERE library_id=?";
  private final KnowledgeQualityAccess access;
  private final ContentRepository content;
  private final JdbcTemplate jdbc;
  private final AuditService audit;

  public KnowledgeGapService(
      KnowledgeQualityAccess access,
      ContentRepository content,
      JdbcTemplate jdbc,
      AuditService audit) {
    this.access = access;
    this.content = content;
    this.jdbc = jdbc;
    this.audit = audit;
  }

  private Gap row(ResultSet row, int index) throws SQLException {
    return new Gap(
        row.getLong(1),
        row.getString(2),
        row.getString(3),
        row.getString(4),
        row.getString(5),
        row.getLong(6),
        row.getTimestamp(7).toInstant(),
        row.getTimestamp(8).toInstant());
  }

  public Page list(String actor, long library, boolean inbox, long before) {
    long user = access.lock(actor, library, inbox, false);
    if (before < 1) throw new ApiException(400, "知识缺口分页无效");
    String suffix = " AND id<? ORDER BY id DESC LIMIT 31";
    List<Gap> rows =
        inbox
            ? jdbc.query(SELECT + suffix, this::row, library, before)
            : jdbc.query(SELECT + " AND reporter_id=?" + suffix, this::row, library, user, before);
    return new Page(rows.stream().limit(30).toList(), rows.size() > 30 ? rows.get(29).id() : null);
  }

  public Gap submit(String actor, long library, String key, String summary, String description) {
    long user = access.lock(actor, library, false, true);
    if (key == null
        || !key.matches(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
      throw new ApiException(400, "提交标识无效");
    key = key.toLowerCase(Locale.ROOT);
    summary = KnowledgeQualityAccess.text(summary, 100, true, "缺口标题");
    description = KnowledgeQualityAccess.text(description, 1000, true, "缺口说明");
    var prior =
        jdbc.query(SELECT + " AND reporter_id=? AND request_key=?", this::row, library, user, key);
    if (!prior.isEmpty()) {
      var gap = prior.getFirst();
      if (!summary.equals(gap.summary()) || !description.equals(gap.description()))
        throw ApiException.conflict();
      return gap;
    }
    long id =
        content.insert(
            "INSERT INTO knowledge_gap(library_id,reporter_id,request_key,summary,description)"
                + " VALUES (?,?,?,?,?)",
            library,
            user,
            key,
            summary,
            description);
    audit.record(actor, "KNOWLEDGE_GAP_SUBMITTED", "KNOWLEDGE_GAP", id);
    return jdbc.query(SELECT + " AND id=?", this::row, library, id).getFirst();
  }

  public Gap transition(
      String actor, long library, long id, long version, String status, String decision) {
    boolean withdraw = "WITHDRAWN".equals(status);
    if (!withdraw && !"RESOLVED".equals(status) && !"DISMISSED".equals(status))
      throw new ApiException(400, "知识缺口状态无效");
    long user = access.lock(actor, library, !withdraw, true);
    String note = KnowledgeQualityAccess.text(decision, 500, !withdraw, "处理说明");
    if (withdraw && !note.isEmpty()) throw new ApiException(400, "撤回无需填写处理说明");
    var rows =
        withdraw
            ? jdbc.query(SELECT + " AND id=? AND reporter_id=?", this::row, library, id, user)
            : jdbc.query(SELECT + " AND id=?", this::row, library, id);
    if (rows.isEmpty()) throw ApiException.hidden();
    var old = rows.getFirst();
    if (old.version() != version || !"OPEN".equals(old.status())) throw ApiException.conflict();
    jdbc.update(
        "UPDATE knowledge_gap SET"
            + " status=?,decision=?,version=version+1,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?",
        status,
        withdraw ? null : note,
        id);
    audit.record(actor, "KNOWLEDGE_GAP_" + status, "KNOWLEDGE_GAP", id);
    return jdbc.query(SELECT + " AND id=?", this::row, library, id).getFirst();
  }
}
