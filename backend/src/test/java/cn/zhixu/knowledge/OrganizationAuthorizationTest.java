package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doAnswer;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.organization.OrganizationService;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
class OrganizationAuthorizationTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired OrganizationService organization;
  @Autowired PlatformTransactionManager transactions;
  @MockitoSpyBean AccountService accounts;
  String actor, revoker, code, groupName;
  long department, group;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      var url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    var suffix = UUID.randomUUID().toString().substring(0, 8);
    actor = "org_actor_" + suffix;
    revoker = "org_revoker_" + suffix;
    code = "org-" + suffix;
    groupName = "org-group-" + suffix;
    for (var name : List.of(actor, revoker))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role)"
              + " VALUES (?,'unused',?,'ADMIN')",
          name,
          name);
    organization.save(actor, null, code, "原部门", null, 0);
    department = jdbc.queryForObject("SELECT id FROM department WHERE code=?", Long.class, code);
  }

  @AfterEach
  void clean() {
    if (group != 0) {
      jdbc.update("DELETE FROM user_group_department WHERE group_id=?", group);
      jdbc.update("DELETE FROM user_group WHERE id=?", group);
    }
    jdbc.update("DELETE FROM department WHERE id=?", department);
    for (var name : List.of(actor, revoker)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", name);
      jdbc.update("DELETE FROM app_user WHERE username=?", name);
    }
  }

  @Test
  void referencedDepartmentCannotBeDeletedOrBroadenDynamicGroup() {
    jdbc.update(
        "INSERT INTO user_group(name,group_type,rule_operator,enabled,created_at,updated_at)"
            + " VALUES (?,'DYNAMIC','AND',TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
        groupName);
    group = jdbc.queryForObject("SELECT id FROM user_group WHERE name=?", Long.class, groupName);
    jdbc.update(
        "INSERT INTO user_group_department(group_id,department_id) VALUES (?,?)",
        group,
        department);
    var failure = assertThrows(ApiException.class, () -> organization.delete(actor, department, 0));
    assertEquals(409, failure.status);
    assertTrue(failure.getMessage().contains("用户组"));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM user_group_department" + " WHERE group_id=? AND department_id=?",
            Long.class,
            group,
            department));
    assertEquals(
        1L,
        jdbc.queryForObject("SELECT COUNT(*) FROM department WHERE id=?", Long.class, department));
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=?" + " AND action='DEPARTMENT_DELETED'",
            Long.class,
            actor));
  }

  @Test
  void saveRechecksAdministratorAfterWaitingForOrganizationLock() throws Exception {
    rejectsAfterDisable(false);
  }

  @Test
  void deleteRechecksAdministratorAfterWaitingForOrganizationLock() throws Exception {
    rejectsAfterDisable(true);
  }

  void rejectsAfterDisable(boolean deleting) throws Exception {
    var initialAuthorization = new CountDownLatch(1);
    doAnswer(
            call -> {
              var result = call.callRealMethod();
              initialAuthorization.countDown();
              return result;
            })
        .when(accounts)
        .requireAdmin(actor);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var pending =
          new TransactionTemplate(transactions)
              .execute(
                  status -> {
                    jdbc.queryForObject(
                        "SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
                    var future =
                        executor.submit(
                            () ->
                                assertThrows(
                                        ApiException.class,
                                        () -> {
                                          if (deleting) organization.delete(actor, department, 0);
                                          else
                                            organization.save(
                                                actor, department, code, "不应保存", null, 0);
                                        })
                                    .status);
                    try {
                      assertTrue(initialAuthorization.await(5, TimeUnit.SECONDS), "初次身份校验未完成");
                    } catch (InterruptedException failure) {
                      Thread.currentThread().interrupt();
                      throw new IllegalStateException(failure);
                    }
                    long actorId =
                        jdbc.queryForObject(
                            "SELECT id FROM app_user WHERE username=?", Long.class, actor);
                    accounts.enabled(revoker, actorId, false);
                    return future;
                  });
      assertNotNull(pending);
      assertEquals(401, pending.get(10, TimeUnit.SECONDS));
    }
    assertEquals(
        "原部门",
        jdbc.queryForObject("SELECT name FROM department WHERE id=?", String.class, department));
    assertEquals(
        0L,
        jdbc.queryForObject("SELECT version FROM department WHERE id=?", Long.class, department));
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=?"
                + " AND action IN ('DEPARTMENT_UPDATED','DEPARTMENT_DELETED')",
            Long.class,
            actor));
  }
}
