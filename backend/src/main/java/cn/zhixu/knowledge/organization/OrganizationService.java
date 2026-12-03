package cn.zhixu.knowledge.organization;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrganizationService {
  public record Department(
      long id, String code, String name, Long parentId, long version, long memberCount) {}

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final AuditService audit;

  public OrganizationService(JdbcTemplate jdbc, AccountService accounts, AuditService audit) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.audit = audit;
  }

  public List<Department> list(String actor) {
    accounts.requireAdmin(actor);
    return jdbc.query(
        """
        SELECT d.id,d.code,d.name,d.parent_id,d.version,
               (SELECT COUNT(*) FROM app_user u WHERE u.department_id=d.id) AS members
        FROM department d ORDER BY d.code
        """,
        (row, index) ->
            new Department(
                row.getLong(1),
                row.getString(2),
                row.getString(3),
                row.getObject(4, Long.class),
                row.getLong(5),
                row.getLong(6)));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void save(String actor, Long id, String code, String name, Long parentId, long version) {
    accounts.requireAdmin(actor);
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
    accounts.requireAdmin(actor);
    if (!code.matches("[A-Za-z0-9_-]{1,32}")) {
      throw new ApiException(400, "部门编码需1至32位字母、数字、下划线或短横线");
    }
    validateParent(id, parentId);
    if (id == null) {
      jdbc.update(
          "INSERT INTO department(code,name,parent_id) VALUES (?,?,?)",
          code,
          name.strip(),
          parentId);
    } else {
      var current =
          jdbc.query(
              "SELECT parent_id FROM department WHERE id=? AND version=?",
              (row, index) -> row.getObject(1, Long.class),
              id,
              version);
      if (current.isEmpty()) throw ApiException.conflict();
      if (!Objects.equals(current.getFirst(), parentId)) lockInheritedLibraries(id, parentId);
      if (jdbc.update(
              "UPDATE department SET code=?,name=?,parent_id=?,version=version+1 WHERE id=? AND"
                  + " version=?",
              code,
              name.strip(),
              parentId,
              id,
              version)
          != 1) throw ApiException.conflict();
    }
    audit.record(
        actor, id == null ? "DEPARTMENT_CREATED" : "DEPARTMENT_UPDATED", "DEPARTMENT", code);
  }

  private void lockInheritedLibraries(long movedDepartment, Long nextParent) {
    // The organization guard stabilizes both paths until the move commits. Library locks
    // serialize active reads and mutations with removal or addition of inherited access.
    var libraries =
        jdbc.queryForList(
            """
            SELECT DISTINCT g.library_id FROM library_department_grant g
            WHERE g.include_descendants=TRUE AND (g.department_id=? OR EXISTS (
              SELECT 1 FROM %s path
              WHERE path.ancestor_id=g.department_id AND path.descendant_id IN (?,?)
            )) ORDER BY g.library_id
            """
                .formatted(DepartmentAncestrySql.RELATION),
            Long.class,
            nextParent,
            movedDepartment,
            nextParent);
    for (long library : libraries)
      jdbc.query(
          "SELECT id FROM knowledge_library WHERE id=? FOR UPDATE",
          (row, index) -> row.getLong(1),
          library);
  }

  private void validateParent(Long id, Long parentId) {
    var visited = new HashSet<Long>();
    Long cursor = parentId;
    while (cursor != null) {
      if (cursor.equals(id) || !visited.add(cursor)) {
        throw new ApiException(400, "部门不能移动到自身或下级部门");
      }
      var parents =
          jdbc.query(
              "SELECT parent_id FROM department WHERE id=?",
              (row, index) -> row.getObject(1, Long.class),
              cursor);
      if (parents.isEmpty()) {
        throw new ApiException(400, "上级部门不存在");
      }
      cursor = parents.getFirst();
    }
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void delete(String actor, long id, long version) {
    accounts.requireAdmin(actor);
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
    accounts.requireAdmin(actor);
    long dependents =
        jdbc.queryForObject("SELECT COUNT(*) FROM department WHERE parent_id=?", Long.class, id)
            + jdbc.queryForObject(
                "SELECT COUNT(*) FROM app_user WHERE department_id=?", Long.class, id);
    if (dependents > 0) {
      throw new ApiException(409, "请先迁移部门成员和下级部门");
    }
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_library WHERE department_id=?", Long.class, id)
        > 0) {
      throw new ApiException(409, "该部门仍有归属知识库");
    }
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM library_department_grant WHERE department_id=?", Long.class, id)
        > 0) {
      throw new ApiException(409, "请先由相应知识库负责人撤销该部门的共享权限");
    }
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM user_group_department WHERE department_id=?", Long.class, id)
        > 0) {
      throw new ApiException(409, "请先调整引用该部门的用户组规则");
    }
    if (jdbc.update("DELETE FROM department WHERE id=? AND version=?", id, version) != 1) {
      throw ApiException.conflict();
    }
    audit.record(actor, "DEPARTMENT_DELETED", "DEPARTMENT", id);
  }
}
