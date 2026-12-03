package cn.zhixu.knowledge.identity;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.organization.DepartmentAncestrySql;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {
  public record Account(
      long id,
      String username,
      String displayName,
      String systemRole,
      boolean enabled,
      @com.fasterxml.jackson.annotation.JsonIgnore long authVersion,
      Long departmentId,
      boolean mustChangePassword) {}

  private final JdbcTemplate jdbc;
  private final PasswordEncoder encoder;
  private final AuditService audit;

  public AccountService(JdbcTemplate jdbc, PasswordEncoder encoder, AuditService audit) {
    this.jdbc = jdbc;
    this.encoder = encoder;
    this.audit = audit;
  }

  public Account require(String username) {
    var users =
        jdbc.query(
            "SELECT"
                + " id,username,display_name,system_role,enabled,auth_version,department_id,must_change_password"
                + " FROM app_user WHERE username=?",
            (r, i) ->
                new Account(
                    r.getLong(1),
                    r.getString(2),
                    r.getString(3),
                    r.getString(4),
                    r.getBoolean(5),
                    r.getLong(6),
                    r.getObject(7, Long.class),
                    r.getBoolean(8)),
            username);
    if (users.isEmpty() || !users.getFirst().enabled()) throw new ApiException(401, "请重新登录");
    return users.getFirst();
  }

  public void requireAdmin(String username) {
    if (!require(username).systemRole().equals("ADMIN")) throw ApiException.forbidden();
  }

  public List<Map<String, Object>> list(String actor) {
    requireAdmin(actor);
    return jdbc.queryForList(
        "SELECT u.id,u.username,u.display_name AS displayName,u.system_role AS"
            + " systemRole,u.enabled,u.department_id AS departmentId,d.name AS"
            + " departmentName,u.profile_version AS profileVersion,u.must_change_password AS"
            + " mustChangePassword FROM app_user u LEFT JOIN department d ON d.id=u.department_id"
            + " ORDER BY u.id LIMIT 200");
  }

  @Transactional
  public void create(String actor, String username, String displayName, String password) {
    create(actor, username, displayName, password, null);
  }

  @Transactional
  public void create(
      String actor, String username, String displayName, String password, Long departmentId) {
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
    requireAdmin(actor);
    if (departmentId != null
        && jdbc.queryForObject(
                "SELECT COUNT(*) FROM department WHERE id=?", Long.class, departmentId)
            != 1) throw new ApiException(400, "部门不存在");
    if (!username.matches("[a-zA-Z0-9_.-]{3,64}")) throw new ApiException(400, "账号需3至64位字母、数字或_.-");
    PasswordRules.validate(password);
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role,department_id) VALUES"
            + " (?,?,?,'USER',?)",
        username,
        encoder.encode(password),
        displayName.strip(),
        departmentId);
    jdbc.update(
        "INSERT INTO password_history(user_id,password_hash) SELECT id,password_hash FROM app_user"
            + " WHERE username=?",
        username);
    audit.record(actor, "ACCOUNT_CREATED", "USER", username);
  }

  @Transactional
  public void enabled(String actor, long id, boolean enabled) {
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
    requireAdmin(actor);
    lockAuthorization(id, null);
    if (require(actor).id() == id) throw new ApiException(400, "不能停用当前管理员自身");
    if (!enabled
        && jdbc.queryForObject(
                "SELECT COUNT(*) FROM app_user WHERE id=? AND system_role='ADMIN'", Long.class, id)
            == 1
        && jdbc.queryForObject(
                "SELECT COUNT(*) FROM app_user WHERE system_role='ADMIN' AND enabled=TRUE",
                Long.class)
            <= 1) throw new ApiException(409, "至少保留一位已启用的系统管理员");
    if (jdbc.update(
            "UPDATE app_user SET enabled=?,auth_version=auth_version+1 WHERE id=?", enabled, id)
        != 1) throw ApiException.hidden();
    audit.record(actor, enabled ? "ACCOUNT_ENABLED" : "ACCOUNT_DISABLED", "USER", id);
  }

  @Transactional
  public void updateProfile(
      String actor, long id, String displayName, Long departmentId, long version) {
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
    requireAdmin(actor);
    if (departmentId != null
        && jdbc.queryForObject(
                "SELECT COUNT(*) FROM department WHERE id=?", Long.class, departmentId)
            != 1) {
      throw new ApiException(400, "部门不存在");
    }
    var departments =
        jdbc.query(
            "SELECT department_id FROM app_user WHERE id=? AND profile_version=?",
            (row, index) -> row.getObject(1, Long.class),
            id,
            version);
    if (departments.isEmpty()) throw ApiException.conflict();
    lockAuthorization(id, departmentId);
    if (jdbc.update(
            "UPDATE app_user SET display_name=?,department_id=?,profile_version=profile_version+1"
                + " WHERE id=? AND profile_version=?",
            displayName.strip(),
            departmentId,
            id,
            version)
        != 1) {
      throw ApiException.conflict();
    }
    audit.record(actor, "ACCOUNT_PROFILE_UPDATED", "USER", id);
  }

  @Transactional
  public void forceLogout(String actor, long id) {
    requireAdmin(actor);
    lockAuthorization(id, null);
    requireAdmin(actor);
    if (jdbc.update("UPDATE app_user SET auth_version=auth_version+1 WHERE id=?", id) != 1) {
      throw ApiException.hidden();
    }
    audit.record(actor, "ACCOUNT_SESSIONS_REVOKED", "USER", id);
  }

  /** Identity mutations always take organization, then ascending library, then user locks. */
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
  public void lockAuthorization(long user, Long nextDepartment) {
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
    lockLibraries(authorizationLibraries(user, nextDepartment));
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
  public void lockAuthorizations(List<Long> users) {
    var targets = new java.util.LinkedHashMap<Long, Long>();
    for (long user : users) targets.put(user, null);
    lockAuthorizationChanges(targets);
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
  public void lockAuthorizationChanges(Map<Long, Long> targets) {
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
    var libraries = new java.util.TreeSet<Long>();
    targets.forEach(
        (user, department) -> libraries.addAll(authorizationLibraries(user, department)));
    lockLibraries(libraries);
    for (long user : targets.keySet().stream().sorted().toList())
      jdbc.queryForObject("SELECT id FROM app_user WHERE id=? FOR UPDATE", Long.class, user);
  }

  private List<Long> authorizationLibraries(long user, Long nextDepartment) {
    var previous =
        jdbc.query(
            "SELECT department_id FROM app_user WHERE id=?",
            (r, i) -> r.getObject(1, Long.class),
            user);
    if (previous.isEmpty()) throw ApiException.hidden();
    return jdbc.query(
        """
        SELECT library_id FROM library_member WHERE user_id=?
        UNION SELECT g.library_id FROM library_department_grant g WHERE g.department_id IN (?,?)
          OR (g.include_descendants=TRUE AND EXISTS (
            SELECT 1 FROM %s path
            WHERE path.ancestor_id=g.department_id AND path.descendant_id IN (?,?)
          ))
        UNION SELECT library_id FROM library_group_grant
        UNION SELECT library_id FROM library_access_request WHERE applicant_id=?
        UNION SELECT id FROM knowledge_library WHERE enterprise_visible=TRUE AND state<>'DELETED'
        UNION SELECT l.id FROM knowledge_library l JOIN app_user u ON u.id=? WHERE u.system_role='ADMIN'
        ORDER BY library_id
        """
            .formatted(DepartmentAncestrySql.RELATION),
        (r, i) -> r.getLong(1),
        user,
        previous.getFirst(),
        nextDepartment,
        previous.getFirst(),
        nextDepartment,
        user,
        user);
  }

  private void lockLibraries(java.util.Collection<Long> libraries) {
    for (long library : libraries)
      jdbc.query(
          "SELECT id FROM knowledge_library WHERE id=? FOR UPDATE",
          (r, i) -> r.getLong(1),
          library);
  }
}
