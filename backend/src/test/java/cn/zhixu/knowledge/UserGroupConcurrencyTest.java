package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.UserGroupService;
import cn.zhixu.knowledge.content.UserGroupSql;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
class UserGroupConcurrencyTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired UserGroupService groups;

  @Test
  void competingMemberAndRuleWritesHaveOneWinnerAndCannotLeaveMixedMembership() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8), admin = "ug_race_admin_" + suffix;
    long adminId = account(admin, "ADMIN"),
        firstId = account("ug_race_a_" + suffix, "USER"),
        secondId = account("ug_race_b_" + suffix, "USER");
    Long groupId = null;
    var workers = Executors.newFixedThreadPool(2);
    try {
      var initial =
          new UserGroupService.Spec(
              "并发组" + suffix, "STATIC", "OR", true, List.of(firstId), List.of(), List.of());
      var group = groups.create(admin, initial);
      groupId = group.id();
      var replacement =
          new UserGroupService.Spec(
              group.name(), "STATIC", "OR", true, List.of(secondId), List.of(), List.of());
      var removal =
          new UserGroupService.Spec(
              group.name(), "STATIC", "OR", false, List.of(), List.of(), List.of());
      var barrier = new CyclicBarrier(3);
      Callable<Integer> replace = () -> update(admin, group.id(), replacement, barrier);
      Callable<Integer> remove = () -> update(admin, group.id(), removal, barrier);
      var left = workers.submit(replace);
      var right = workers.submit(remove);
      barrier.await(15, TimeUnit.SECONDS);
      int a = left.get(25, TimeUnit.SECONDS), b = right.get(25, TimeUnit.SECONDS);
      assertTrue(a == 200 && b == 409 || a == 409 && b == 200);
      var latest = groups.read(admin, group.id());
      assertEquals(1, latest.version());
      assertEquals(a == 200, List.of(secondId).equals(latest.memberIds()));
      assertEquals(a == 200, latest.enabled());
      var effective =
          jdbc.query(
              "SELECT u.id FROM user_group g JOIN app_user u ON "
                  + UserGroupSql.eligible("g", "u")
                  + " WHERE g.id=? ORDER BY u.id",
              (row, n) -> row.getLong(1),
              group.id());
      assertEquals(a == 200 ? List.of(secondId) : List.of(), effective);
      assertEquals(
          1L,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='USER_GROUP_UPDATED'",
              Long.class,
              admin));
    } finally {
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(30, TimeUnit.SECONDS));
      if (groupId != null) jdbc.update("DELETE FROM user_group WHERE id=?", groupId);
      jdbc.update("DELETE FROM audit_event WHERE actor=?", admin);
      jdbc.update("DELETE FROM app_user WHERE id IN (?,?,?)", adminId, firstId, secondId);
    }
  }

  private int update(String admin, long id, UserGroupService.Spec spec, CyclicBarrier barrier)
      throws Exception {
    barrier.await(15, TimeUnit.SECONDS);
    try {
      groups.update(admin, id, 0, spec);
      return 200;
    } catch (ApiException error) {
      return error.status;
    }
  }

  private long account(String name, String role) {
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " (?,'unused',?,?)",
        name,
        name,
        role);
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
  }
}
