package cn.zhixu.knowledge.model;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.conversation.AnswerModel;
import cn.zhixu.knowledge.identity.AccountService;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class ModelConfigurationService {
  public record Parameters(
      int topK, String searchMode, BigDecimal temperature, int contextBudget) {}

  public record Draft(long version, Parameters parameters, String changeNote) {}

  public record Configuration(
      long version,
      Parameters parameters,
      String changeNote,
      Long publishedRevision,
      Instant updatedAt) {}

  public record Revision(
      long revision,
      Parameters parameters,
      String changeNote,
      String engineId,
      String indexProfile,
      String fingerprint,
      String publishedBy,
      Instant publishedAt) {}

  public record History(List<Revision> items, Long nextBefore) {}

  public record Snapshot(String source, Long revision, Parameters parameters, String fingerprint) {}

  public record Capabilities(
      String engineId,
      String indexProfile,
      boolean reranking,
      boolean vectorIndex,
      String contextUnit) {}

  private static final String INDEX = "keyword-chunks-v1";
  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final AuditService audit;
  private final AnswerModel model;

  public ModelConfigurationService(
      JdbcTemplate jdbc, AccountService accounts, AuditService audit, AnswerModel model) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.audit = audit;
    this.model = model;
  }

  private void admin(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword() || !account.systemRole().equals("ADMIN"))
      throw ApiException.forbidden();
  }

  private Parameters parameters(java.sql.ResultSet row) throws java.sql.SQLException {
    return new Parameters(
        row.getInt("top_k"),
        row.getString("search_mode"),
        row.getBigDecimal("temperature"),
        row.getInt("context_budget"));
  }

  private Configuration configuration(boolean lock) {
    return jdbc.queryForObject(
        "SELECT * FROM model_configuration WHERE id=1" + (lock ? " FOR UPDATE" : ""),
        (r, n) ->
            new Configuration(
                r.getLong("version"),
                parameters(r),
                r.getString("change_note"),
                r.getObject("published_revision", Long.class),
                r.getTimestamp("updated_at").toInstant()));
  }

  public Configuration get(String actor) {
    admin(actor);
    var result = configuration(false);
    admin(actor);
    return result;
  }

  public Capabilities capabilities(String actor) {
    admin(actor);
    return new Capabilities(model.engine(), INDEX, false, false, "UNICODE_CODE_POINTS");
  }

  private void validate(Parameters p) {
    if (p == null
        || p.topK() < 1
        || p.topK() > 50
        || !List.of("fulltext", "exact").contains(p.searchMode() == null ? "" : p.searchMode())
        || p.temperature() == null
        || p.temperature().compareTo(BigDecimal.ZERO) < 0
        || p.temperature().compareTo(BigDecimal.valueOf(2)) > 0
        || p.temperature().stripTrailingZeros().scale() > 2
        || p.contextBudget() < 2048
        || p.contextBudget() > 64000) throw new ApiException(400, "请检查检索条数、检索方式、温度及上下文预算");
  }

  private void note(String value) {
    if (value == null
        || value.length() > 500
        || value
            .codePoints()
            .anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\r' && ch != '\t'))
      throw new ApiException(400, "版本说明超出长度或包含不支持的控制字符");
  }

  private boolean same(Parameters a, Parameters b) {
    return a.topK() == b.topK()
        && a.searchMode().equals(b.searchMode())
        && a.contextBudget() == b.contextBudget()
        && a.temperature().compareTo(b.temperature()) == 0;
  }

  public Configuration save(String actor, Draft draft) {
    admin(actor);
    if (draft.version() < 0) throw new ApiException(400, "版本号无效");
    validate(draft.parameters());
    note(draft.changeNote());
    var current = configuration(true);
    if (current.version() != draft.version()) throw ApiException.conflict();
    if (same(current.parameters(), draft.parameters())
        && current.changeNote().equals(draft.changeNote())) {
      admin(actor);
      return current;
    }
    var p = draft.parameters();
    jdbc.update(
        "UPDATE model_configuration SET top_k=?,search_mode=?,temperature=?,context_budget=?,"
            + "change_note=?,version=version+1,updated_at=CURRENT_TIMESTAMP(6) WHERE id=1",
        p.topK(),
        p.searchMode(),
        p.temperature(),
        p.contextBudget(),
        draft.changeNote());
    audit.record(actor, "MODEL_CONFIGURATION_SAVED", "MODEL_CONFIGURATION", 1);
    admin(actor);
    return configuration(false);
  }

  private Revision row(java.sql.ResultSet r, int n) throws java.sql.SQLException {
    return new Revision(
        r.getLong("revision"),
        parameters(r),
        r.getString("change_note"),
        r.getString("engine_id"),
        r.getString("index_profile"),
        r.getString("fingerprint"),
        r.getString("published_by"),
        r.getTimestamp("published_at").toInstant());
  }

  private String fingerprint(Parameters p, String engine, String index) {
    String value =
        p.topK()
            + "\u0000"
            + p.searchMode()
            + "\u0000"
            + p.temperature().stripTrailingZeros().toPlainString()
            + "\u0000"
            + p.contextBudget()
            + "\u0000"
            + engine
            + "\u0000"
            + index;
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }

  private void compatible(Revision value) {
    validate(value.parameters());
    if (!value
        .fingerprint()
        .equals(fingerprint(value.parameters(), value.engineId(), value.indexProfile())))
      throw new ApiException(409, "已发布配置校验失败，请联系管理员");
    if (!value.engineId().equals(model.engine()) || !value.indexProfile().equals(INDEX))
      throw new ApiException(409, "配置与当前模型或索引不兼容，请先准备兼容模型与索引");
  }

  private Revision revision(long number) {
    var found =
        jdbc.query(
            "SELECT * FROM model_configuration_revision WHERE revision=?", this::row, number);
    if (found.isEmpty()) throw ApiException.hidden();
    var result = found.getFirst();
    compatible(result);
    return result;
  }

  public Revision getRevision(String actor, long number) {
    admin(actor);
    var result = revision(number);
    admin(actor);
    return result;
  }

  public History history(String actor, Long before, int size) {
    admin(actor);
    if ((before != null && before < 1) || size < 1 || size > 50)
      throw new ApiException(400, "历史分页参数无效");
    var rows =
        jdbc.query(
            "SELECT * FROM model_configuration_revision WHERE revision<? ORDER BY revision DESC"
                + " LIMIT ?",
            this::row,
            before == null ? Long.MAX_VALUE : before,
            size + 1);
    var items = List.copyOf(rows.subList(0, Math.min(size, rows.size())));
    admin(actor);
    return new History(items, rows.size() > size ? items.getLast().revision() : null);
  }

  public Configuration publish(String actor, long version) {
    admin(actor);
    var current = configuration(true);
    if (current.version() != version) throw ApiException.conflict();
    validate(current.parameters());
    note(current.changeNote());
    if (current.publishedRevision() != null) {
      var active = revision(current.publishedRevision());
      if (same(active.parameters(), current.parameters())
          && active.changeNote().equals(current.changeNote())) {
        admin(actor);
        return current;
      }
    }
    long number =
        jdbc.queryForObject(
            "SELECT COALESCE(MAX(revision),0)+1 FROM model_configuration_revision", Long.class);
    var p = current.parameters();
    jdbc.update(
        "INSERT INTO"
            + " model_configuration_revision(revision,top_k,search_mode,temperature,context_budget,change_note,engine_id,index_profile,fingerprint,published_by)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?)",
        number,
        p.topK(),
        p.searchMode(),
        p.temperature(),
        p.contextBudget(),
        current.changeNote(),
        model.engine(),
        INDEX,
        fingerprint(p, model.engine(), INDEX),
        accounts.require(actor).displayName());
    jdbc.update(
        "UPDATE model_configuration SET published_revision=?,version=version+1,"
            + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=1",
        number);
    audit.record(actor, "MODEL_CONFIGURATION_PUBLISHED", "MODEL_CONFIGURATION", number);
    admin(actor);
    return configuration(false);
  }

  public Configuration activate(String actor, long version, long number) {
    admin(actor);
    var current = configuration(true);
    if (current.version() != version) throw ApiException.conflict();
    revision(number);
    if (Objects.equals(current.publishedRevision(), number)) {
      admin(actor);
      return current;
    }
    jdbc.update(
        "UPDATE model_configuration SET published_revision=?,version=version+1,"
            + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=1",
        number);
    audit.record(actor, "MODEL_CONFIGURATION_ACTIVATED", "MODEL_CONFIGURATION", number);
    admin(actor);
    return configuration(false);
  }

  public Snapshot snapshot(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    var rows =
        jdbc.query(
            "SELECT r.* FROM model_configuration c JOIN model_configuration_revision r"
                + " ON r.revision=c.published_revision WHERE c.id=1",
            this::row);
    if (rows.isEmpty()) {
      var p = new Parameters(3, "fulltext", BigDecimal.ZERO, 16000);
      return new Snapshot("BUILTIN", null, p, fingerprint(p, model.engine(), INDEX));
    }
    var result = rows.getFirst();
    compatible(result);
    return new Snapshot("PUBLISHED", result.revision(), result.parameters(), result.fingerprint());
  }
}
