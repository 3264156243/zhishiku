package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class UserGroupService {
  public record Spec(
      String name,
      String type,
      String operator,
      Boolean enabled,
      List<Long> memberIds,
      List<Long> departmentIds,
      List<Long> accountIds) {}

  public record Group(
      long id,
      String name,
      String type,
      String operator,
      boolean enabled,
      long version,
      List<Long> memberIds,
      List<Long> departmentIds,
      List<Long> accountIds) {}

  public record Candidate(long id, String username, String displayName, Long departmentId) {}

  public record Department(long id, String code, String name) {}

  public record Page<T>(List<T> items, Long nextBefore) {}

  public record Preview(long total, List<Candidate> items, Long nextAfter) {}

  public record Grant(long groupId, String name, boolean enabled, List<String> permissions) {}

  public record Directory(long version, boolean writable, List<Grant> grants) {}

  public record GroupCandidate(long id, String name, String type, boolean enabled, long version) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final Clock clock;

  public UserGroupService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      AuditService audit,
      Clock clock) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
    this.clock = clock;
  }

  private void admin(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword() || !"ADMIN".equals(account.systemRole()))
      throw ApiException.forbidden();
  }

  private void organizationLock() {
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
  }

  private void manager(String actor, long library) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    content.requireManage(library, account.id());
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_library WHERE id=? AND state<>'DELETED'",
            Long.class,
            library)
        != 1) throw ApiException.hidden();
  }

  private static String query(String query) {
    if (query == null || query.length() > 100 || query.indexOf('\0') >= 0)
      throw new ApiException(400, "搜索词最多100字符");
    return query.strip();
  }

  private static void cursor(long cursor) {
    if (cursor <= 0) throw new ApiException(400, "分页游标无效");
  }

  private static void ids(List<Long> values, int maximum) {
    if (values == null
        || values.size() > maximum
        || values.stream().anyMatch(id -> id == null || id <= 0)
        || new HashSet<>(values).size() != values.size())
      throw new ApiException(400, "成员或规则包含无效、重复或过量的条目");
  }

  private static void validate(Spec spec) {
    if (spec == null
        || spec.name() == null
        || spec.name().isBlank()
        || spec.name().length() > 100
        || spec.name().indexOf('\0') >= 0
        || spec.enabled() == null
        || !Set.of("STATIC", "DYNAMIC").contains(Objects.toString(spec.type(), ""))
        || !Set.of("AND", "OR").contains(Objects.toString(spec.operator(), "")))
      throw new ApiException(400, "请填写有效的组名称、类型及规则");
    ids(spec.memberIds(), 500);
    ids(spec.departmentIds(), 20);
    ids(spec.accountIds(), 100);
    if ("STATIC".equals(spec.type())) {
      if (!spec.departmentIds().isEmpty()
          || !spec.accountIds().isEmpty()
          || !"OR".equals(spec.operator())) throw new ApiException(400, "静态组仅使用手工成员，规则操作符应为OR");
    } else if (!spec.memberIds().isEmpty()
        || spec.departmentIds().isEmpty() && spec.accountIds().isEmpty())
      throw new ApiException(400, "动态组至少选择一个部门或账号条件，不使用静态成员");
  }

  private static String placeholders(int count) {
    return String.join(",", Collections.nCopies(count, "?"));
  }

  private void existingAccounts(List<Long> ids) {
    if (ids.isEmpty()) return;
    long found =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM app_user WHERE enabled=TRUE AND must_change_password=FALSE AND id"
                + " IN ("
                + placeholders(ids.size())
                + ")",
            Long.class,
            ids.toArray());
    if (found != ids.size()) throw new ApiException(400, "仅可选择已启用且无需强制改密的企业账号");
  }

  private void existingDepartments(List<Long> ids) {
    if (ids.isEmpty()) return;
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM department WHERE id IN (" + placeholders(ids.size()) + ")",
            Long.class,
            ids.toArray())
        != ids.size()) throw new ApiException(400, "有部门条件已不存在，请重新选择");
  }

  private void validateReferences(Spec spec) {
    existingAccounts(spec.memberIds());
    existingAccounts(spec.accountIds());
    existingDepartments(spec.departmentIds());
  }

  private Group group(long id) {
    var result =
        jdbc.query(
            "SELECT id,name,group_type,rule_operator,enabled,version FROM user_group WHERE id=?",
            (row, index) ->
                new Group(
                    row.getLong(1),
                    row.getString(2),
                    row.getString(3),
                    row.getString(4),
                    row.getBoolean(5),
                    row.getLong(6),
                    jdbc.query(
                        "SELECT user_id FROM user_group_member WHERE group_id=? ORDER BY user_id"
                            + " LIMIT 500",
                        (r, n) -> r.getLong(1),
                        id),
                    jdbc.query(
                        "SELECT department_id FROM user_group_department WHERE group_id=? ORDER BY"
                            + " department_id LIMIT 20",
                        (r, n) -> r.getLong(1),
                        id),
                    jdbc.query(
                        "SELECT user_id FROM user_group_account WHERE group_id=? ORDER BY user_id"
                            + " LIMIT 100",
                        (r, n) -> r.getLong(1),
                        id)),
            id);
    return result.stream().findFirst().orElseThrow(ApiException::hidden);
  }

  public Group read(String actor, long id) {
    admin(actor);
    var result = group(id);
    admin(actor);
    return result;
  }

  public Page<Group> list(String actor, String q, long before) {
    admin(actor);
    cursor(before);
    String term = query(q);
    var ids =
        jdbc.query(
            "SELECT id FROM user_group WHERE id<? AND LOCATE(?,name)>0 ORDER BY id DESC LIMIT 21",
            (r, n) -> r.getLong(1),
            before,
            term);
    var result = ids.stream().limit(20).map(this::group).toList();
    admin(actor);
    return new Page<>(result, ids.size() > 20 ? result.getLast().id() : null);
  }

  private void replace(long id, Spec spec) {
    jdbc.update("DELETE FROM user_group_member WHERE group_id=?", id);
    jdbc.update("DELETE FROM user_group_department WHERE group_id=?", id);
    jdbc.update("DELETE FROM user_group_account WHERE group_id=?", id);
    for (long user : spec.memberIds())
      jdbc.update("INSERT INTO user_group_member(group_id,user_id) VALUES (?,?)", id, user);
    for (long department : spec.departmentIds())
      jdbc.update(
          "INSERT INTO user_group_department(group_id,department_id) VALUES (?,?)", id, department);
    for (long user : spec.accountIds())
      jdbc.update("INSERT INTO user_group_account(group_id,user_id) VALUES (?,?)", id, user);
  }

  public Group create(String actor, Spec spec) {
    admin(actor);
    organizationLock();
    admin(actor);
    validate(spec);
    validateReferences(spec);
    var key = new GeneratedKeyHolder();
    var now = Timestamp.from(Instant.now(clock));
    try {
      jdbc.update(
          connection -> {
            var statement =
                connection.prepareStatement(
                    "INSERT INTO"
                        + " user_group(name,group_type,rule_operator,enabled,created_at,updated_at)"
                        + " VALUES (?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, spec.name().strip());
            statement.setString(2, spec.type());
            statement.setString(3, spec.operator());
            statement.setBoolean(4, spec.enabled());
            statement.setTimestamp(5, now);
            statement.setTimestamp(6, now);
            return statement;
          },
          key);
    } catch (DuplicateKeyException duplicate) {
      throw new ApiException(409, "已有同名用户组");
    }
    long id = key.getKey().longValue();
    replace(id, spec);
    admin(actor);
    audit.record(actor, "USER_GROUP_CREATED", "USER_GROUP", id);
    return group(id);
  }

  public Group update(String actor, long id, long version, Spec spec) {
    admin(actor);
    organizationLock();
    admin(actor);
    for (long library :
        jdbc.query(
            "SELECT library_id FROM library_group_grant WHERE group_id=? ORDER BY library_id",
            (r, n) -> r.getLong(1),
            id)) content.lock(library);
    if (jdbc.query("SELECT id FROM user_group WHERE id=? FOR UPDATE", (r, n) -> r.getLong(1), id)
        .isEmpty()) throw ApiException.hidden();
    validate(spec);
    var previous = group(id);
    existingAccounts(
        spec.memberIds().stream().filter(user -> !previous.memberIds().contains(user)).toList());
    existingAccounts(
        spec.accountIds().stream().filter(user -> !previous.accountIds().contains(user)).toList());
    existingDepartments(spec.departmentIds());
    if (version < 0) throw new ApiException(400, "版本无效");
    try {
      if (jdbc.update(
              "UPDATE user_group SET"
                  + " name=?,group_type=?,rule_operator=?,enabled=?,version=version+1,updated_at=?"
                  + " WHERE id=? AND version=?",
              spec.name().strip(),
              spec.type(),
              spec.operator(),
              spec.enabled(),
              Timestamp.from(Instant.now(clock)),
              id,
              version)
          != 1) throw ApiException.conflict();
    } catch (DuplicateKeyException duplicate) {
      throw new ApiException(409, "已有同名用户组");
    }
    replace(id, spec);
    admin(actor);
    audit.record(actor, "USER_GROUP_UPDATED", "USER_GROUP", id);
    return group(id);
  }

  public Page<Candidate> candidates(String actor, String q, long before) {
    admin(actor);
    cursor(before);
    String term = query(q);
    var items =
        jdbc.query(
            "SELECT id,username,display_name,department_id FROM app_user WHERE id<? AND"
                + " enabled=TRUE AND must_change_password=FALSE AND (LOCATE(?,username)>0 OR"
                + " LOCATE(?,display_name)>0) ORDER BY id DESC LIMIT 31",
            (r, n) ->
                new Candidate(
                    r.getLong(1), r.getString(2), r.getString(3), r.getObject(4, Long.class)),
            before,
            term,
            term);
    admin(actor);
    var visible = List.copyOf(items.subList(0, Math.min(30, items.size())));
    return new Page<>(visible, items.size() > 30 ? visible.getLast().id() : null);
  }

  public List<Department> departments(String actor, String q) {
    admin(actor);
    String term = query(q);
    var result =
        jdbc.query(
            "SELECT id,code,name FROM department WHERE LOCATE(?,code)>0 OR LOCATE(?,name)>0 ORDER"
                + " BY id DESC LIMIT 30",
            (r, n) -> new Department(r.getLong(1), r.getString(2), r.getString(3)),
            term,
            term);
    admin(actor);
    return result;
  }

  public Preview preview(String actor, Spec spec, long after) {
    admin(actor);
    organizationLock();
    admin(actor);
    validate(spec);
    existingDepartments(spec.departmentIds());
    for (var ids : List.of(spec.memberIds(), spec.accountIds()))
      if (!ids.isEmpty()
          && jdbc.queryForObject(
                  "SELECT COUNT(*) FROM app_user WHERE id IN (" + placeholders(ids.size()) + ")",
                  Long.class,
                  ids.toArray())
              != ids.size()) throw new ApiException(400, "规则中的账号已不存在");
    if (after < 0) throw new ApiException(400, "分页游标无效");
    var parameters = new ArrayList<Object>();
    String condition;
    if ("STATIC".equals(spec.type())) {
      condition =
          spec.memberIds().isEmpty()
              ? "FALSE"
              : "u.id IN (" + placeholders(spec.memberIds().size()) + ")";
      parameters.addAll(spec.memberIds());
    } else {
      var dimensions = new ArrayList<String>();
      if (!spec.departmentIds().isEmpty()) {
        dimensions.add("u.department_id IN (" + placeholders(spec.departmentIds().size()) + ")");
        parameters.addAll(spec.departmentIds());
      }
      if (!spec.accountIds().isEmpty()) {
        dimensions.add("u.id IN (" + placeholders(spec.accountIds().size()) + ")");
        parameters.addAll(spec.accountIds());
      }
      condition = "(" + String.join(" " + spec.operator() + " ", dimensions) + ")";
    }
    String where =
        " FROM app_user u WHERE u.enabled=TRUE AND u.must_change_password=FALSE AND " + condition;
    long total = jdbc.queryForObject("SELECT COUNT(*)" + where, Long.class, parameters.toArray());
    parameters.add(after);
    var result =
        jdbc.query(
            "SELECT u.id,u.username,u.display_name,u.department_id"
                + where
                + " AND u.id>? ORDER BY u.id LIMIT 21",
            (r, n) ->
                new Candidate(
                    r.getLong(1), r.getString(2), r.getString(3), r.getObject(4, Long.class)),
            parameters.toArray());
    var visible = List.copyOf(result.subList(0, Math.min(20, result.size())));
    admin(actor);
    return new Preview(total, visible, result.size() > 20 ? visible.getLast().id() : null);
  }

  public Directory grants(String actor, long library) {
    manager(actor, library);
    content.lock(library);
    manager(actor, library);
    var grants =
        jdbc.query(
            "SELECT g.group_id,u.name,u.enabled,g.can_edit,g.can_download FROM library_group_grant"
                + " g JOIN user_group u ON u.id=g.group_id WHERE g.library_id=? ORDER BY g.group_id"
                + " LIMIT 50",
            (r, n) -> {
              var permissions = new ArrayList<String>();
              permissions.add("READ");
              if (r.getBoolean(4)) permissions.add("EDIT");
              if (r.getBoolean(5)) permissions.add("DOWNLOAD");
              return new Grant(r.getLong(1), r.getString(2), r.getBoolean(3), permissions);
            },
            library);
    manager(actor, library);
    return jdbc.queryForObject(
        "SELECT version,state FROM knowledge_library WHERE id=?",
        (r, n) -> new Directory(r.getLong(1), "ACTIVE".equals(r.getString(2)), grants),
        library);
  }

  public Page<GroupCandidate> grantCandidates(String actor, long library, String q, long before) {
    manager(actor, library);
    cursor(before);
    String term = query(q);
    var result =
        jdbc.query(
            "SELECT id,name,group_type,enabled,version FROM user_group WHERE enabled=TRUE AND id<?"
                + " AND LOCATE(?,name)>0 ORDER BY id DESC LIMIT 31",
            (r, n) ->
                new GroupCandidate(
                    r.getLong(1), r.getString(2), r.getString(3), r.getBoolean(4), r.getLong(5)),
            before,
            term);
    manager(actor, library);
    var visible = List.copyOf(result.subList(0, Math.min(30, result.size())));
    return new Page<>(visible, result.size() > 30 ? visible.getLast().id() : null);
  }

  private void changeGrant(String actor, long library, long version) {
    organizationLock();
    content.lock(library);
    manager(actor, library);
    content.requireWritable(library);
    if (version < 0) throw new ApiException(400, "版本无效");
    if (jdbc.queryForObject("SELECT version FROM knowledge_library WHERE id=?", Long.class, library)
        != version) throw ApiException.conflict();
  }

  public void saveGrant(
      String actor, long library, long group, List<String> permissions, long version) {
    manager(actor, library);
    if (permissions == null
        || permissions.isEmpty()
        || permissions.size() > 3
        || permissions.stream().anyMatch(Objects::isNull)
        || new HashSet<>(permissions).size() != permissions.size()
        || !permissions.contains("READ")
        || !Set.of("READ", "EDIT", "DOWNLOAD").containsAll(permissions))
      throw new ApiException(400, "用户组授权只支持阅读、编辑和下载，且必须包含阅读");
    changeGrant(actor, library, version);
    content.requireShareableLibrary(library);
    var enabled =
        jdbc.query(
            "SELECT enabled FROM user_group WHERE id=? FOR UPDATE",
            (r, n) -> r.getBoolean(1),
            group);
    if (enabled.isEmpty()) throw ApiException.hidden();
    if (!enabled.getFirst()) throw new ApiException(409, "用户组已停用，请重新选择");
    boolean present =
        jdbc.queryForObject(
                "SELECT COUNT(*) FROM library_group_grant WHERE library_id=? AND group_id=?",
                Long.class,
                library,
                group)
            == 1;
    if (present)
      jdbc.update(
          "UPDATE library_group_grant SET can_edit=?,can_download=? WHERE library_id=? AND"
              + " group_id=?",
          permissions.contains("EDIT"),
          permissions.contains("DOWNLOAD"),
          library,
          group);
    else {
      if (jdbc.queryForObject(
              "SELECT COUNT(*) FROM library_group_grant WHERE library_id=?", Long.class, library)
          >= 50) throw new ApiException(409, "每个知识库最多授权50个用户组");
      jdbc.update(
          "INSERT INTO library_group_grant(library_id,group_id,can_edit,can_download) VALUES"
              + " (?,?,?,?)",
          library,
          group,
          permissions.contains("EDIT"),
          permissions.contains("DOWNLOAD"));
    }
    jdbc.update("UPDATE knowledge_library SET version=version+1 WHERE id=?", library);
    manager(actor, library);
    audit.record(actor, "USER_GROUP_LIBRARY_GRANTED", "LIBRARY", library + ":" + group);
  }

  public void revokeGrant(String actor, long library, long group, long version) {
    manager(actor, library);
    changeGrant(actor, library, version);
    if (jdbc.update(
            "DELETE FROM library_group_grant WHERE library_id=? AND group_id=?", library, group)
        != 1) throw ApiException.hidden();
    jdbc.update("UPDATE knowledge_library SET version=version+1 WHERE id=?", library);
    manager(actor, library);
    audit.record(actor, "USER_GROUP_LIBRARY_REVOKED", "LIBRARY", library + ":" + group);
  }
}
