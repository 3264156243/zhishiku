package cn.zhixu.knowledge.organization;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class DirectorySyncService {
  public record Start(Long fromCursor, Long toCursor, Integer expectedPeople) {}

  public record Change(
      String externalId,
      long revision,
      String action,
      String username,
      String displayName,
      String departmentCode) {}

  public record Page(Integer number, Boolean last, List<Change> changes) {}

  public record Run(
      String id,
      long fromCursor,
      long toCursor,
      int expectedPeople,
      int receivedPeople,
      int nextPage,
      String state,
      int appliedPeople,
      int skippedPeople) {}

  public record Overview(long cursor, List<Run> recent) {}

  private record Binding(long user, long revision, String hash, String username, String role) {}

  private record Planned(Change change, Binding binding, Long department, String hash) {}

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final AuditService audit;
  private final ObjectMapper mapper;

  public DirectorySyncService(
      JdbcTemplate jdbc, AccountService accounts, AuditService audit, ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.audit = audit;
    this.mapper = mapper;
  }

  private void admin(String actor) {
    var account = accounts.require(actor);
    if (!"ADMIN".equals(account.systemRole()) || account.mustChangePassword())
      throw ApiException.forbidden();
  }

  private long cursor(boolean lock) {
    return jdbc.queryForObject(
        "SELECT cursor_value FROM directory_sync_cursor WHERE id=1" + (lock ? " FOR UPDATE" : ""),
        Long.class);
  }

  private Run row(java.sql.ResultSet r, int index) throws java.sql.SQLException {
    return new Run(
        r.getString("id"),
        r.getLong("from_cursor"),
        r.getLong("to_cursor"),
        r.getInt("expected_people"),
        r.getInt("received_people"),
        r.getInt("next_page"),
        r.getString("state"),
        r.getInt("applied_people"),
        r.getInt("skipped_people"));
  }

  private Run run(UUID id, boolean lock) {
    var rows =
        jdbc.query(
            "SELECT * FROM directory_sync_run WHERE id=?" + (lock ? " FOR UPDATE" : ""),
            this::row,
            id.toString());
    if (rows.isEmpty()) throw ApiException.hidden();
    return rows.getFirst();
  }

  public Overview overview(String actor) {
    admin(actor);
    return new Overview(
        cursor(false),
        jdbc.query(
            "SELECT * FROM directory_sync_run ORDER BY created_at DESC,id DESC LIMIT 20",
            this::row));
  }

  public Run start(String actor, Start input) {
    admin(actor);
    if (input.fromCursor() == null
        || input.toCursor() == null
        || input.expectedPeople() == null
        || input.fromCursor() < 0
        || input.toCursor() <= input.fromCursor()
        || input.expectedPeople() < 0
        || input.expectedPeople() > 500) throw new ApiException(400, "游标或预计人数无效，每批最多500人");
    long previous = cursor(true);
    admin(actor);
    if (previous != input.fromCursor()
        || jdbc.queryForObject(
                "SELECT COUNT(*) FROM directory_sync_run WHERE state IN ('STAGING','READY')",
                Long.class)
            != 0) throw ApiException.conflict();
    var id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO directory_sync_run(id,from_cursor,to_cursor,expected_people,state)"
            + " VALUES (?,?,?,?,'STAGING')",
        id.toString(),
        input.fromCursor(),
        input.toCursor(),
        input.expectedPeople());
    audit.record(actor, "DIRECTORY_SYNC_STARTED", "DIRECTORY_SYNC", id);
    return run(id, false);
  }

  public Run stage(String actor, UUID id, Page page) {
    admin(actor);
    var current = run(id, true);
    admin(actor);
    if (page.number() == null || page.last() == null) throw new ApiException(400, "页码和末页标志必填");
    if (!current.state().equals("STAGING") || page.number() != current.nextPage())
      throw ApiException.conflict();
    if (page.number() < 0
        || page.number() >= 20
        || !page.last() && page.number() == 19
        || page.changes() == null
        || page.changes().size() > 100
        || page.changes().isEmpty() && !(page.last() && current.expectedPeople() == 0))
      throw new ApiException(400, "每页最多100人，每批最多20页");
    int count = current.receivedPeople() + page.changes().size();
    if (count > current.expectedPeople() || page.last() != (count == current.expectedPeople()))
      throw new ApiException(409, "目录分页人数与批次声明不一致");
    Set<String> keys = new HashSet<>();
    for (var item : page.changes()) {
      var change = normalize(item);
      if (!keys.add(change.externalId())
          || jdbc.queryForObject(
                  "SELECT COUNT(*) FROM directory_sync_stage WHERE run_id=? AND external_id=?",
                  Long.class,
                  current.id(),
                  change.externalId())
              != 0) throw new ApiException(409, "同一批次包含重复外部身份");
      jdbc.update(
          "INSERT INTO directory_sync_stage(run_id,external_id,change_json) VALUES (?,?,?)",
          current.id(),
          change.externalId(),
          json(change));
    }
    jdbc.update(
        "UPDATE directory_sync_run SET received_people=?,next_page=next_page+1,state=? WHERE id=?",
        count,
        page.last() ? "READY" : "STAGING",
        current.id());
    return run(id, false);
  }

  public Run incomplete(String actor, UUID id) {
    admin(actor);
    var current = run(id, true);
    admin(actor);
    if (current.state().equals("INCOMPLETE")) return current;
    if (!List.of("STAGING", "READY").contains(current.state())) throw ApiException.conflict();
    clear(current.id());
    jdbc.update("UPDATE directory_sync_run SET state='INCOMPLETE' WHERE id=?", current.id());
    audit.record(actor, "DIRECTORY_SYNC_INCOMPLETE", "DIRECTORY_SYNC", id);
    return run(id, false);
  }

  public Run commit(String actor, UUID id) {
    admin(actor);
    long previousCursor = cursor(true);
    var current = run(id, true);
    admin(actor);
    if (current.state().equals("COMMITTED")) return current;
    if (!current.state().equals("READY") || current.fromCursor() != previousCursor)
      throw ApiException.conflict();
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
    admin(actor);
    var changes =
        jdbc.query(
            "SELECT change_json FROM directory_sync_stage WHERE run_id=? ORDER BY external_id",
            (r, i) -> decode(r.getString(1)),
            current.id());
    if (changes.size() != current.expectedPeople()) throw ApiException.conflict();

    var targets = new HashMap<Long, Long>();
    var newNames = new HashSet<String>();
    var plans = new ArrayList<Planned>();
    for (var change : changes) {
      var plan = plan(change, newNames);
      if (plan == null) continue;
      plans.add(plan);
      if (plan.binding() != null) targets.put(plan.binding().user(), plan.department());
    }
    accounts.lockAuthorizationChanges(targets);
    for (var plan : plans) apply(actor, plan);
    admin(actor);
    clear(current.id());
    jdbc.update("UPDATE directory_sync_cursor SET cursor_value=? WHERE id=1", current.toCursor());
    jdbc.update(
        "UPDATE directory_sync_run SET state='COMMITTED',applied_people=?,skipped_people=? WHERE"
            + " id=?",
        plans.size(),
        changes.size() - plans.size(),
        current.id());
    audit.record(actor, "DIRECTORY_SYNC_COMMITTED", "DIRECTORY_SYNC", id);
    return run(id, false);
  }

  private Planned plan(Change change, Set<String> newNames) {
    var rows =
        jdbc.query(
            """
            SELECT i.user_id,i.source_revision,i.event_hash,u.username,u.system_role
            FROM directory_identity i JOIN app_user u ON u.id=i.user_id WHERE i.external_id=?
            """,
            (r, i) ->
                new Binding(
                    r.getLong(1), r.getLong(2), r.getString(3), r.getString(4), r.getString(5)),
            change.externalId());
    var binding = rows.isEmpty() ? null : rows.getFirst();
    var hash = fingerprint(change);
    if (binding != null) {
      if (!binding.role().equals("USER")) throw ApiException.forbidden();
      if (change.revision() < binding.revision()) return null;
      if (change.revision() == binding.revision()) {
        if (!hash.equals(binding.hash())) throw new ApiException(409, "同一目录版本内容不一致");
        return null;
      }
    }
    if (change.action().equals("LEAVE")) {
      if (binding == null) throw new ApiException(409, "离职记录尚无本地身份映射");
      return new Planned(change, binding, null, hash);
    }
    if (binding == null) {
      if (!newNames.add(change.username())
          || jdbc.queryForObject(
                  "SELECT COUNT(*) FROM app_user WHERE LOWER(username)=?",
                  Long.class,
                  change.username())
              != 0) throw new ApiException(409, "目录账号名与现有账号冲突");
    } else if (!binding.username().equals(change.username())) {
      throw new ApiException(409, "目录账号名不能替换已绑定账号");
    }
    var departments =
        jdbc.query(
            "SELECT id FROM department WHERE code=?",
            (r, i) -> r.getLong(1),
            change.departmentCode());
    if (departments.size() != 1) throw new ApiException(409, "目录记录引用的本地部门不存在");
    return new Planned(change, binding, departments.getFirst(), hash);
  }

  private void apply(String actor, Planned plan) {
    var change = plan.change();
    var binding = plan.binding();
    if (binding == null) {
      jdbc.update(
          """
          INSERT INTO app_user(username,password_hash,display_name,system_role,department_id,enabled,must_change_password)
          VALUES (?,'!directory-not-provisioned',?,'USER',?,FALSE,TRUE)
          """,
          change.username(),
          change.displayName(),
          plan.department());
      long user =
          jdbc.queryForObject(
              "SELECT id FROM app_user WHERE username=?", Long.class, change.username());
      jdbc.update(
          "INSERT INTO directory_identity(external_id,user_id,source_revision,event_hash) VALUES"
              + " (?,?,?,?)",
          change.externalId(),
          user,
          change.revision(),
          plan.hash());
      audit.record(actor, "DIRECTORY_ACCOUNT_PROVISIONED", "USER", user);
      return;
    }
    if (change.action().equals("LEAVE")) {
      if (jdbc.update(
              "UPDATE app_user SET enabled=FALSE,auth_version=auth_version+1 WHERE id=? AND"
                  + " enabled=TRUE",
              binding.user())
          == 1) audit.record(actor, "DIRECTORY_ACCOUNT_DISABLED", "USER", binding.user());
    } else {
      jdbc.update(
          """
          UPDATE app_user SET display_name=?,department_id=?,profile_version=profile_version+1
          WHERE id=?
          """,
          change.displayName(),
          plan.department(),
          binding.user());
      audit.record(actor, "DIRECTORY_ACCOUNT_UPDATED", "USER", binding.user());
    }
    jdbc.update(
        "UPDATE directory_identity SET source_revision=?,event_hash=? WHERE external_id=?",
        change.revision(),
        plan.hash(),
        change.externalId());
  }

  private Change normalize(Change change) {
    if (change == null
        || change.externalId() == null
        || !change.externalId().matches("[a-z0-9_.-]{1,64}")
        || change.revision() < 1) throw new ApiException(400, "外部身份编号或版本无效");
    if ("LEAVE".equals(change.action())) {
      if (change.username() != null
          || change.displayName() != null
          || change.departmentCode() != null) throw new ApiException(400, "离职记录仅接受外部编号、版本及操作");
      return change;
    }
    if (!"UPSERT".equals(change.action())
        || change.username() == null
        || !change.username().matches("[a-z0-9_.-]{3,64}")
        || change.departmentCode() == null
        || !change.departmentCode().matches("[A-Za-z0-9_-]{1,32}")
        || change.displayName() == null) throw new ApiException(400, "人员映射字段无效");
    String name = change.displayName().strip();
    if (name.isEmpty()
        || name.length() > 100
        || name.codePoints().anyMatch(Character::isISOControl))
      throw new ApiException(400, "人员显示名称无效");
    return new Change(
        change.externalId(),
        change.revision(),
        change.action(),
        change.username(),
        name,
        change.departmentCode());
  }

  private void clear(String id) {
    jdbc.update("DELETE FROM directory_sync_stage WHERE run_id=?", id);
  }

  private String json(Change change) {
    try {
      return mapper.writeValueAsString(change);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Cannot encode directory change", failure);
    }
  }

  private Change decode(String json) {
    try {
      return mapper.readValue(json, Change.class);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Cannot decode directory change", failure);
    }
  }

  private String fingerprint(Change change) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(json(change).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }
}
