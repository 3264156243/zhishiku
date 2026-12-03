package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DepartmentSharingService {
  public record Grant(
      long departmentId,
      String code,
      String name,
      String role,
      boolean canDownload,
      boolean includeDescendants) {}

  public record Directory(long version, boolean writable, List<Grant> grants) {}

  public record Candidate(long id, String code, String name) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;

  public DepartmentSharingService(
      JdbcTemplate jdbc, ContentRepository content, AccountService accounts, AuditService audit) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
  }

  private void owner(String actor, long library) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()
        || !content.manageable(account.id()).stream().anyMatch(l -> l.id() == library))
      throw ApiException.forbidden();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Directory directory(String actor, long library) {
    owner(actor, library);
    content.lock(library);
    owner(actor, library);
    var grants =
        jdbc.query(
            """
            SELECT g.department_id,d.code,d.name,g.member_role,g.can_download,g.include_descendants
            FROM library_department_grant g JOIN department d ON d.id=g.department_id
            WHERE g.library_id=? ORDER BY d.code,d.id
            """,
            (entry, n) ->
                new Grant(
                    entry.getLong(1),
                    entry.getString(2),
                    entry.getString(3),
                    entry.getString(4),
                    entry.getBoolean(5),
                    entry.getBoolean(6)),
            library);
    return jdbc.queryForObject(
        "SELECT version,state FROM knowledge_library WHERE id=?",
        (row, index) -> new Directory(row.getLong(1), "ACTIVE".equals(row.getString(2)), grants),
        library);
  }

  public List<Candidate> candidates(String actor, long library, String query) {
    owner(actor, library);
    String term = query.strip();
    if (term.length() > 64) throw new ApiException(400, "部门搜索词不能超过64字符");
    var results =
        jdbc.query(
            """
            SELECT id,code,name FROM department WHERE LOCATE(?,code)>0 OR LOCATE(?,name)>0
            ORDER BY code,id LIMIT 30
            """,
            (row, index) -> new Candidate(row.getLong(1), row.getString(2), row.getString(3)),
            term,
            term);
    owner(actor, library);
    return results;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void save(
      String actor, long library, long department, String role, boolean canDownload, long version) {
    save(actor, library, department, role, canDownload, null, version);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void save(
      String actor,
      long library,
      long department,
      String role,
      boolean canDownload,
      Boolean includeDescendants,
      long version) {
    owner(actor, library);
    if (!Set.of("READER", "EDITOR").contains(role)) throw new ApiException(400, "部门权限只能设为阅读者或编辑者");
    lockChange(actor, library, version);
    if (!content.departmentExists(department)) throw new ApiException(400, "部门不存在");
    var existing =
        jdbc.queryForList(
            "SELECT include_descendants FROM library_department_grant WHERE library_id=? AND"
                + " department_id=?",
            Boolean.class,
            library,
            department);
    boolean descendants =
        includeDescendants == null
            ? !existing.isEmpty() && existing.getFirst()
            : includeDescendants;
    if (!existing.isEmpty()) {
      jdbc.update(
          """
          UPDATE library_department_grant SET member_role=?,can_download=?,include_descendants=?
          WHERE library_id=? AND department_id=?
          """,
          role,
          canDownload,
          descendants,
          library,
          department);
    } else {
      if (jdbc.queryForObject(
              "SELECT COUNT(*) FROM library_department_grant WHERE library_id=?",
              Long.class,
              library)
          >= 100) throw new ApiException(409, "一个知识库最多共享给100个部门");
      content.insertDepartmentGrant(library, department, role, canDownload, descendants);
    }
    audit.record(actor, "DEPARTMENT_SHARE_GRANTED_" + role, "LIBRARY", library + ":" + department);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void revoke(String actor, long library, long department, long version) {
    owner(actor, library);
    lockChange(actor, library, version);
    if (jdbc.update(
            "DELETE FROM library_department_grant WHERE library_id=? AND department_id=?",
            library,
            department)
        != 1) throw ApiException.hidden();
    audit.record(actor, "DEPARTMENT_SHARE_REVOKED", "LIBRARY", library + ":" + department);
  }

  private void lockChange(String actor, long library, long version) {
    // Department moves and grant mutations acquire organization then library in that order.
    content.lockOrganization();
    content.lock(library);
    owner(actor, library);
    content.requireWritable(library);
    content.requireShareableLibrary(library);
    if (jdbc.update(
            "UPDATE knowledge_library SET version=version+1 WHERE id=? AND version=?",
            library,
            version)
        != 1) throw ApiException.conflict();
  }
}
