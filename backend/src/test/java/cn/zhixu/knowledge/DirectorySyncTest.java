package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.organization.DirectorySyncService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
class DirectorySyncTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired DirectorySyncService service;
  @MockitoSpyBean AuditService audit;

  @Test
  void failureAtFinalAuditRollsBackAccountsMappingsAndCursorThenSameBatchCanCommit()
      throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://127\\.0\\.0\\.1:3306/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    String administrator = "ds_admin_" + suffix;
    String username = "ds_person_" + suffix;
    String department = "ds_" + suffix;
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " (?,'unused',?,'ADMIN')",
        administrator,
        administrator);
    jdbc.update("INSERT INTO department(code,name) VALUES (?,?)", department, "同步测试部");
    long cursor = service.overview(administrator).cursor();
    UUID id = null;
    try {
      id =
          UUID.fromString(
              service
                  .start(administrator, new DirectorySyncService.Start(cursor, cursor + 1, 1))
                  .id());
      final UUID batch = id;
      service.stage(
          administrator,
          batch,
          new DirectorySyncService.Page(
              0,
              true,
              List.of(
                  new DirectorySyncService.Change(
                      username, 1, "UPSERT", username, "合成人员", department))));
      doThrow(new IllegalStateException("test audit failure"))
          .when(audit)
          .record(administrator, "DIRECTORY_SYNC_COMMITTED", "DIRECTORY_SYNC", batch);
      assertThrows(IllegalStateException.class, () -> service.commit(administrator, batch));
      assertEquals(cursor, service.overview(administrator).cursor());
      assertEquals(
          "READY",
          service.overview(administrator).recent().stream()
              .filter(run -> run.id().equals(batch.toString()))
              .findFirst()
              .orElseThrow()
              .state());
      assertEquals(
          0L,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM app_user WHERE username=?", Long.class, username));
      assertEquals(
          0L,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM directory_identity WHERE external_id=?", Long.class, username));
      assertEquals(
          0L,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM audit_event WHERE actor=? AND"
                  + " action='DIRECTORY_ACCOUNT_PROVISIONED'",
              Long.class,
              administrator));
      doCallRealMethod()
          .when(audit)
          .record(administrator, "DIRECTORY_SYNC_COMMITTED", "DIRECTORY_SYNC", batch);
      assertEquals("COMMITTED", service.commit(administrator, batch).state());
      assertEquals(cursor + 1, service.overview(administrator).cursor());
      assertEquals(
          1L,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM directory_identity WHERE external_id=?", Long.class, username));
    } finally {
      if (id != null) jdbc.update("DELETE FROM directory_sync_run WHERE id=?", id.toString());
      jdbc.update("DELETE FROM directory_identity WHERE external_id=?", username);
      jdbc.update("DELETE FROM audit_event WHERE actor=?", administrator);
      jdbc.update("DELETE FROM app_user WHERE username IN (?,?)", administrator, username);
      jdbc.update("DELETE FROM department WHERE code=?", department);
      jdbc.update("UPDATE directory_sync_cursor SET cursor_value=? WHERE id=1", cursor);
    }
  }
}
