package cn.zhixu.knowledge.model;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class PromptTemplateService {
  public record Draft(
      long version, String systemPrompt, String businessPrompt, String changeNote) {}

  public record Template(
      String key,
      long version,
      String systemPrompt,
      String businessPrompt,
      String changeNote,
      Long publishedRevision,
      Instant updatedAt) {}

  public record Revision(
      long revision,
      String systemPrompt,
      String businessPrompt,
      String changeNote,
      String fingerprint,
      String publishedBy,
      Instant publishedAt) {}

  public record RevisionSummary(
      long revision, String changeNote, String publishedBy, Instant publishedAt) {}

  public record History(List<RevisionSummary> items, Long nextBefore) {}

  public record Snapshot(
      String source,
      long revision,
      String fingerprint,
      String systemPrompt,
      String businessPrompt) {}

  private static final Pattern VARIABLE =
      Pattern.compile("\\{\\{\\s*([a-zA-Z_][a-zA-Z_0-9]*)\\s*}}", Pattern.MULTILINE);
  private static final String DEFAULT_QA =
      """
      用户问题：
      {{question}}

      本轮编号的授权摘录：
      {{context}}

      请直接回答资料明确支持的问题。只有关键词时，说明资料中与该关键词直接相关的事实。
      """;
  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final AuditService audit;

  public PromptTemplateService(JdbcTemplate jdbc, AccountService accounts, AuditService audit) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.audit = audit;
  }

  private void admin(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword() || !account.systemRole().equals("ADMIN"))
      throw ApiException.forbidden();
  }

  private String key(String value) {
    if (!List.of("QA", "WRITING").contains(value)) throw new ApiException(400, "不支持的提示词场景");
    return value;
  }

  private Template template(String key, boolean lock) {
    return jdbc.queryForObject(
        "SELECT * FROM model_prompt_template WHERE template_key=?" + (lock ? " FOR UPDATE" : ""),
        (r, n) ->
            new Template(
                r.getString("template_key"),
                r.getLong("version"),
                r.getString("system_prompt"),
                r.getString("business_prompt"),
                r.getString("change_note"),
                r.getObject("published_revision", Long.class),
                r.getTimestamp("updated_at").toInstant()),
        key);
  }

  public Template get(String actor, String key) {
    admin(actor);
    var result = template(key(key), false);
    admin(actor);
    return result;
  }

  private String text(String value, int limit, boolean required) {
    if (value == null
        || value.length() > limit
        || (required && value.isBlank())
        || value
            .codePoints()
            .anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\r' && ch != '\t'))
      throw new ApiException(400, "提示词为空、超出长度限制或包含不支持的控制字符");
    return value;
  }

  private void validate(String key, Draft draft) {
    if (draft.version() < 0) throw new ApiException(400, "版本号无效");
    text(draft.systemPrompt(), 4000, true);
    text(draft.businessPrompt(), 8000, true);
    text(draft.changeNote(), 500, false);
    if (VARIABLE.matcher(draft.systemPrompt()).find())
      throw new ApiException(400, "系统提示词使用固定指令，变量请放入业务提示词");
    Set<String> allowed = key.equals("QA") ? Set.of("question", "context") : Set.of("input");
    var matcher = VARIABLE.matcher(draft.businessPrompt());
    while (matcher.find())
      if (!allowed.contains(matcher.group(1))) throw new ApiException(400, "业务提示词包含不支持的变量");
  }

  public Template save(String actor, String key, Draft draft) {
    admin(actor);
    key = key(key);
    validate(key, draft);
    var current = template(key, true);
    if (current.version() != draft.version()) throw ApiException.conflict();
    if (current.systemPrompt().equals(draft.systemPrompt())
        && current.businessPrompt().equals(draft.businessPrompt())
        && current.changeNote().equals(draft.changeNote())) {
      admin(actor);
      return current;
    }
    jdbc.update(
        "UPDATE model_prompt_template SET"
            + " system_prompt=?,business_prompt=?,change_note=?,version=version+1,updated_at=CURRENT_TIMESTAMP(6)"
            + " WHERE template_key=?",
        draft.systemPrompt(),
        draft.businessPrompt(),
        draft.changeNote(),
        key);
    audit.record(actor, "PROMPT_DRAFT_SAVED", "MODEL_PROMPT", key);
    admin(actor);
    return template(key, false);
  }

  private Revision revision(String key, long number) {
    var found =
        jdbc.query(
            "SELECT * FROM model_prompt_revision WHERE template_key=? AND revision=?",
            (r, n) ->
                new Revision(
                    r.getLong("revision"),
                    r.getString("system_prompt"),
                    r.getString("business_prompt"),
                    r.getString("change_note"),
                    r.getString("fingerprint"),
                    r.getString("published_by"),
                    r.getTimestamp("published_at").toInstant()),
            key,
            number);
    if (found.isEmpty()) throw ApiException.hidden();
    var result = found.getFirst();
    if (!result.fingerprint().equals(fingerprint(result.systemPrompt(), result.businessPrompt())))
      throw new ApiException(409, "已发布提示词校验失败，请联系管理员");
    return result;
  }

  public Revision getRevision(String actor, String key, long number) {
    admin(actor);
    var result = revision(key(key), number);
    admin(actor);
    return result;
  }

  public History history(String actor, String key, Long before, int size) {
    admin(actor);
    key = key(key);
    if ((before != null && before < 1) || size < 1 || size > 50)
      throw new ApiException(400, "历史分页参数无效");
    var rows =
        jdbc.query(
            "SELECT revision,change_note,published_by,published_at FROM model_prompt_revision WHERE"
                + " template_key=? AND revision<? ORDER BY revision DESC LIMIT ?",
            (r, n) ->
                new RevisionSummary(
                    r.getLong(1), r.getString(2), r.getString(3), r.getTimestamp(4).toInstant()),
            key,
            before == null ? Long.MAX_VALUE : before,
            size + 1);
    boolean more = rows.size() > size;
    var items = List.copyOf(rows.subList(0, Math.min(size, rows.size())));
    admin(actor);
    return new History(items, more ? items.getLast().revision() : null);
  }

  public Template publish(String actor, String key, long version) {
    admin(actor);
    key = key(key);
    var current = template(key, true);
    if (current.version() != version) throw ApiException.conflict();
    validate(
        key,
        new Draft(version, current.systemPrompt(), current.businessPrompt(), current.changeNote()));
    if (current.publishedRevision() != null) {
      var active = revision(key, current.publishedRevision());
      if (active.systemPrompt().equals(current.systemPrompt())
          && active.businessPrompt().equals(current.businessPrompt())
          && active.changeNote().equals(current.changeNote())) {
        admin(actor);
        return current;
      }
    }
    long number =
        jdbc.queryForObject(
            "SELECT COALESCE(MAX(revision),0)+1 FROM model_prompt_revision WHERE template_key=?",
            Long.class,
            key);
    jdbc.update(
        "INSERT INTO"
            + " model_prompt_revision(template_key,revision,system_prompt,business_prompt,change_note,fingerprint,published_by)"
            + " VALUES (?,?,?,?,?,?,?)",
        key,
        number,
        current.systemPrompt(),
        current.businessPrompt(),
        current.changeNote(),
        fingerprint(current.systemPrompt(), current.businessPrompt()),
        accounts.require(actor).displayName());
    jdbc.update(
        "UPDATE model_prompt_template SET"
            + " published_revision=?,version=version+1,updated_at=CURRENT_TIMESTAMP(6) WHERE"
            + " template_key=?",
        number,
        key);
    audit.record(actor, "PROMPT_PUBLISHED", "MODEL_PROMPT", key + ":" + number);
    admin(actor);
    return template(key, false);
  }

  public Template activate(String actor, String key, long version, long number) {
    admin(actor);
    key = key(key);
    var current = template(key, true);
    if (current.version() != version) throw ApiException.conflict();
    revision(key, number);
    if (Objects.equals(current.publishedRevision(), number)) {
      admin(actor);
      return current;
    }
    jdbc.update(
        "UPDATE model_prompt_template SET"
            + " published_revision=?,version=version+1,updated_at=CURRENT_TIMESTAMP(6) WHERE"
            + " template_key=?",
        number,
        key);
    audit.record(actor, "PROMPT_VERSION_ACTIVATED", "MODEL_PROMPT", key + ":" + number);
    admin(actor);
    return template(key, false);
  }

  public Snapshot answerSnapshot() {
    // One SQL statement reads one immutable pair, even during concurrent publication.
    var rows =
        jdbc.query(
            "SELECT r.* FROM model_prompt_template t JOIN model_prompt_revision r ON"
                + " r.template_key=t.template_key AND r.revision=t.published_revision WHERE"
                + " t.template_key='QA'",
            (r, n) ->
                new Snapshot(
                    "PUBLISHED",
                    r.getLong("revision"),
                    r.getString("fingerprint"),
                    r.getString("system_prompt"),
                    r.getString("business_prompt")));
    if (rows.isEmpty())
      return new Snapshot("BUILTIN", 2, fingerprint("", DEFAULT_QA), "", DEFAULT_QA);
    var snapshot = rows.getFirst();
    if (!snapshot
        .fingerprint()
        .equals(fingerprint(snapshot.systemPrompt(), snapshot.businessPrompt())))
      throw new ApiException(409, "已发布提示词校验失败，请联系管理员");
    return snapshot;
  }

  public String renderBusiness(Snapshot snapshot, String question, String context) {
    var matcher = VARIABLE.matcher(snapshot.businessPrompt());
    var rendered = new StringBuilder();
    while (matcher.find())
      matcher.appendReplacement(
          rendered,
          java.util.regex.Matcher.quoteReplacement(
              switch (matcher.group(1)) {
                case "question" -> question;
                case "context" -> context;
                default -> "";
              }));
    matcher.appendTail(rendered);
    return rendered.toString();
  }

  private String fingerprint(String system, String business) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      digest.update(system.getBytes(StandardCharsets.UTF_8));
      digest.update((byte) 0);
      digest.update(business.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest.digest());
    } catch (java.security.NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }
}
