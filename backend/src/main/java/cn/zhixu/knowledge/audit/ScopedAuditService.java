package cn.zhixu.knowledge.audit;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

/** An additive read-only duty. Never consulted by content authorization. */
@Service
public class ScopedAuditService {
  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final AuditService audit;

  public ScopedAuditService(JdbcTemplate jdbc, AccountService accounts, AuditService audit) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.audit = audit;
  }

  public record Scope(long id, String name) {}

  public record Policy(long version, List<Long> libraryIds, List<Scope> libraries) {}

  public record Page(List<Map<String, Object>> items, Long nextBefore) {}

  public boolean hasScope(String actor) {
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM account_audit_scope WHERE user_id=?",
            Long.class,
            accounts.require(actor).id())
        > 0;
  }

  public List<Scope> libraries(String actor) {
    long user = accounts.require(actor).id();
    return jdbc.query(
        "SELECT l.id,l.name FROM knowledge_library l JOIN account_audit_scope s ON"
            + " s.library_id=l.id WHERE s.user_id=? ORDER BY l.id",
        (r, i) -> new Scope(r.getLong(1), r.getString(2)),
        user);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Policy policy(String actor, long user) {
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Long.class);
    accounts.requireAdmin(actor);
    var versions =
        jdbc.queryForList("SELECT audit_version FROM app_user WHERE id=?", Long.class, user);
    if (versions.isEmpty()) throw ApiException.hidden();
    var ids =
        jdbc.queryForList(
            "SELECT library_id FROM account_audit_scope WHERE user_id=? ORDER BY library_id",
            Long.class,
            user);
    // Keep every selected option even when the general inventory exceeds the picker bound.
    var libraries =
        jdbc.query(
            "SELECT id,name FROM knowledge_library WHERE id IN (SELECT library_id FROM"
                + " account_audit_scope WHERE user_id=?) OR id IN (SELECT id FROM (SELECT id FROM"
                + " knowledge_library ORDER BY id LIMIT 500) inventory) ORDER BY id",
            (r, i) -> new Scope(r.getLong(1), r.getString(2)),
            user);
    return new Policy(versions.getFirst(), ids, libraries);
  }

  @Transactional
  public void set(String actor, long user, long version, List<Long> requested) {
    if (requested == null
        || requested.size() > 200
        || requested.stream().anyMatch(x -> x == null || x < 1)
        || new HashSet<>(requested).size() != requested.size())
      throw new ApiException(400, "审计范围需为不重复的知识库，最多200个");
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Long.class);
    accounts.requireAdmin(actor);
    var current =
        jdbc.queryForList(
            "SELECT audit_version FROM app_user WHERE id=? FOR UPDATE", Long.class, user);
    if (current.isEmpty()) throw ApiException.hidden();
    if (current.getFirst() != version) throw ApiException.conflict();
    for (long id : requested)
      if (jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_library WHERE id=?", Long.class, id)
          != 1) throw new ApiException(400, "知识库不存在，请刷新范围");
    jdbc.update(
        "UPDATE app_user SET audit_version=audit_version+1 WHERE id=? AND audit_version=?",
        user,
        version);
    jdbc.update("DELETE FROM account_audit_scope WHERE user_id=?", user);
    for (long id : new TreeSet<>(requested))
      jdbc.update("INSERT INTO account_audit_scope(user_id,library_id) VALUES (?,?)", user, id);
    audit.record(actor, "AUDIT_SCOPE_UPDATED", "USER", user);
  }

  private void authorize(String actor, long library) {
    long user = accounts.require(actor).id();
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM account_audit_scope WHERE user_id=? AND library_id=?",
            Long.class,
            user,
            library)
        != 1) throw ApiException.hidden();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Page events(String actor, long library, String kind, long before) {
    authorize(actor, library);
    if (before < 1 || !Set.of("operations", "retention").contains(kind))
      throw new ApiException(400, "审计筛选参数无效");
    List<Map<String, Object>> rows;
    if (kind.equals("retention"))
      rows =
          jdbc.queryForList(
              "SELECT id,document_id AS documentId,actor,actor_name AS"
                  + " actorName,action,reason,hold_version AS holdVersion,created_at AS createdAt"
                  + " FROM document_retention_event WHERE library_id=? AND id<? ORDER BY id DESC"
                  + " LIMIT 21",
              library,
              before);
    else
      rows =
          jdbc.queryForList(
              "SELECT a.id,d.id AS documentId,a.actor,a.action,a.created_at AS createdAt FROM"
                  + " audit_event a JOIN knowledge_document d ON a.resource_type='DOCUMENT' AND"
                  + " a.resource_id=CONCAT('',d.id) WHERE d.library_id=? AND a.action IN"
                  + " ('DOCUMENT_RECYCLED','DOCUMENT_RESTORED','DOCUMENT_PERMANENTLY_ERASED') AND"
                  + " a.id<? ORDER BY a.id DESC LIMIT 21",
              library,
              before);
    authorize(actor, library);
    var visible = rows.stream().limit(20).toList();
    return new Page(
        visible, rows.size() > 20 ? ((Number) visible.getLast().get("id")).longValue() : null);
  }
}
