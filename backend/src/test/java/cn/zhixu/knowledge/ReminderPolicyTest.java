package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.DocumentMetadataService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.notification.GovernanceTodoService;
import cn.zhixu.knowledge.notification.ReminderPolicyService;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(ReminderPolicyTest.TestTime.class)
class ReminderPolicyTest {
  static final Instant NOW = Instant.parse("2026-11-14T08:00:00.123456Z");

  @TestConfiguration
  static class TestTime {
    @Bean
    @Primary
    Clock policyClock() {
      return Clock.fixed(NOW, ZoneOffset.UTC);
    }
  }

  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired DocumentMetadataService metadata;
  @Autowired GovernanceService governance;
  @Autowired ReminderPolicyService policies;
  @Autowired GovernanceTodoService todos;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  final List<Long> libraries = new ArrayList<>();
  String owner, editor, outsider;
  long library;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Disposable database required");
    }
    var suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "policy_owner_" + suffix;
    editor = "policy_editor_" + suffix;
    outsider = "policy_other_" + suffix;
    for (String actor : List.of(owner, editor, outsider))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,'USER')",
          actor,
          actor);
    library = library();
  }

  long id(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  long library() {
    long value = content.createLibrary(owner, "提醒策略测试", "");
    libraries.add(value);
    content.member(owner, value, id(editor), "EDITOR");
    return value;
  }

  @AfterEach
  void cleanup() {
    for (long value : libraries) {
      for (String table :
          List.of(
              "document_metadata_history",
              "governance_todo_acknowledgement",
              "document_metadata",
              "document_search_chunk",
              "document_tag",
              "document_text_chunk",
              "revision_text_chunk",
              "document_revision",
              "document_acl",
              "document_task"))
        jdbc.update(
            "DELETE FROM "
                + table
                + " WHERE document_id IN (SELECT id FROM knowledge_document WHERE library_id=?)",
            value);
      jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", value);
      jdbc.update("DELETE FROM library_reminder_policy WHERE library_id=?", value);
      jdbc.update("DELETE FROM library_member WHERE library_id=?", value);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", value);
    }
    for (String actor : List.of(owner, editor, outsider)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", actor);
      jdbc.update("DELETE FROM app_user WHERE username=?", actor);
    }
  }

  long document(long lib, String title, Instant expiry) {
    long doc = content.upload(editor, lib, title + ".txt", title.getBytes(StandardCharsets.UTF_8));
    content.transition(editor, doc, 0, "submit");
    content.transition(owner, doc, 1, "approve");
    metadata.saveValidity(owner, doc, null, expiry, null, 2);
    return doc;
  }

  int failure(Runnable action) {
    return assertThrows(ApiException.class, action::run).status;
  }

  long count() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM library_reminder_policy WHERE library_id=?", Long.class, library);
  }

  GovernanceTodoService.Result list(String state, int page, int size) {
    return todos.list(owner, state, page, size);
  }

  @Test
  void defaultReadDoesNotCreateRowsAndSameValueSaveAdvancesVersion() {
    var value = policies.read(owner, library);
    assertTrue(value.enabled());
    assertEquals(7, value.advanceDays());
    assertEquals(0, value.policyVersion());
    assertEquals(1, policies.list(owner).size());
    assertEquals(0, count());
    policies.save(owner, library, true, 7, 0);
    policies.save(owner, library, true, 7, 1);
    assertEquals(2, policies.read(owner, library).policyVersion());
    assertEquals(
        2,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND"
                + " action='LIBRARY_REMINDER_POLICY_SAVED'",
            Long.class,
            owner));
  }

  @Test
  void staleAndInvalidSavesLeavePolicyAndAuditUnchanged() {
    policies.save(owner, library, true, 365, 0);
    assertEquals(409, failure(() -> policies.save(owner, library, false, 1, 0)));
    for (int days : List.of(-1, 366))
      assertEquals(400, failure(() -> policies.save(owner, library, true, days, 1)));
    assertEquals(400, failure(() -> policies.save(owner, library, true, 1, -1)));
    assertEquals(365, policies.read(owner, library).advanceDays());
    assertEquals(1, policies.read(owner, library).policyVersion());
  }

  @Test
  void editorOutsiderAndAdminHaveNoOwnerBypass() {
    assertEquals(403, failure(() -> policies.read(editor, library)));
    assertEquals(403, failure(() -> policies.save(editor, library, false, 0, 0)));
    jdbc.update("UPDATE app_user SET system_role='ADMIN' WHERE username=?", outsider);
    assertEquals(404, failure(() -> policies.read(outsider, library)));
    assertTrue(policies.list(outsider).isEmpty());
    assertTrue(policies.list(editor).isEmpty());
    jdbc.update("UPDATE knowledge_library SET owner_id=? WHERE id=?", id(editor), library);
    assertEquals(403, failure(() -> policies.read(owner, library)));
    assertTrue(policies.list(owner).isEmpty());
    assertEquals(0, count());
  }

  @Test
  void archivedReadOnlyDeletedHiddenAndDisabledAccountsRejected() {
    governance.lifecycle(owner, library, "archive", 0);
    assertFalse(policies.read(owner, library).canEdit());
    assertEquals(409, failure(() -> policies.save(owner, library, false, 0, 0)));
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    assertEquals(403, failure(() -> policies.list(owner)));
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE username=?", owner);
    assertEquals(401, failure(() -> policies.read(owner, library)));
    jdbc.update("UPDATE app_user SET enabled=TRUE WHERE username=?", owner);
    jdbc.update("UPDATE knowledge_library SET state='DELETED' WHERE id=?", library);
    assertTrue(policies.list(owner).isEmpty());
    assertEquals(404, failure(() -> policies.read(owner, library)));
  }

  @Test
  void zeroDaysIncludesOnlyExpiryAndEachLibraryWindowAffectsTotalBeforePaging() {
    long second = library();
    policies.save(owner, library, true, 0, 0);
    policies.save(owner, second, true, 30, 0);
    long expired = document(library, "恰好到期", NOW);
    document(library, "未来一微秒", NOW.plusNanos(1000));
    long boundary = document(second, "三十天边界", NOW.plus(Duration.ofDays(30)));
    document(second, "超出三十天", NOW.plus(Duration.ofDays(30)).plusNanos(1000));
    var first = list("all", 0, 1);
    var next = list("all", 1, 1);
    assertEquals(2, first.total());
    assertEquals(expired, first.items().getFirst().documentId());
    assertEquals(boundary, next.items().getFirst().documentId());
    assertEquals("DUE_SOON", next.items().getFirst().stage());
  }

  @Test
  void disabledPolicyHidesBothStagesAndAcknowledgementsRejectStaleWindow() {
    long doc = document(library, "临期", NOW.plus(Duration.ofDays(5)));
    document(library, "到期", NOW.minusSeconds(1));
    assertEquals(2, list("all", 0, 20).total());
    policies.save(owner, library, false, 7, 0);
    assertEquals(0, list("all", 0, 20).total());
    assertEquals(
        409,
        failure(() -> todos.acknowledge(owner, doc, NOW.plus(Duration.ofDays(5)), "DUE_SOON")));
    policies.save(owner, library, true, 4, 1);
    assertEquals(1, list("all", 0, 20).total());
    assertEquals(
        409,
        failure(() -> todos.acknowledge(owner, doc, NOW.plus(Duration.ofDays(5)), "DUE_SOON")));
  }

  @Test
  void existingAcknowledgementSurvivesDisableAndWindowShrinkAndReopen() {
    long doc = document(library, "临期知悉", NOW.plus(Duration.ofDays(5)));
    todos.acknowledge(owner, doc, NOW.plus(Duration.ofDays(5)), "DUE_SOON");
    policies.save(owner, library, false, 7, 0);
    assertEquals(0, list("acknowledged", 0, 20).total());
    policies.save(owner, library, true, 4, 1);
    assertEquals(0, list("all", 0, 20).total());
    policies.save(owner, library, true, 7, 2);
    assertEquals(1, list("acknowledged", 0, 20).total());
    assertEquals(0, list("pending", 0, 20).total());
  }

  @Test
  void reminderPolicyDoesNotOverrideDocumentAcl() {
    long doc = document(library, "受限", NOW);
    policies.save(owner, library, true, 365, 0);
    governance.access(owner, doc, true, List.of(id(editor)), content.read(owner, doc).version());
    assertEquals(0, list("all", 0, 20).total());
    assertEquals(404, failure(() -> todos.acknowledge(owner, doc, NOW, "EXPIRED")));
  }

  @Test
  void auditFailureRollsBackInitialInsertAndLaterUpdate() {
    doThrow(new IllegalStateException("Simulated policy audit failure"))
        .when(audit)
        .record(owner, "LIBRARY_REMINDER_POLICY_SAVED", "LIBRARY", library);
    assertThrows(IllegalStateException.class, () -> policies.save(owner, library, false, 0, 0));
    assertEquals(0, count());
    jdbc.update(
        "INSERT INTO library_reminder_policy(library_id,enabled,advance_days,policy_version) VALUES"
            + " (?,TRUE,7,1)",
        library);
    assertThrows(IllegalStateException.class, () -> policies.save(owner, library, false, 0, 1));
    assertEquals(1, policies.read(owner, library).policyVersion());
    assertTrue(policies.read(owner, library).enabled());
  }

  @Test
  void concurrentFirstSavesHaveOneWinnerAndOneConflict() throws Exception {
    var ready = new java.util.concurrent.CountDownLatch(2);
    var start = new java.util.concurrent.CountDownLatch(1);
    try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var futures = new ArrayList<java.util.concurrent.Future<Integer>>();
      for (int days : List.of(3, 30))
        futures.add(
            executor.submit(
                () -> {
                  ready.countDown();
                  assertTrue(start.await(10, java.util.concurrent.TimeUnit.SECONDS));
                  try {
                    policies.save(owner, library, true, days, 0);
                    return 204;
                  } catch (ApiException failure) {
                    return failure.status;
                  }
                }));
      assertTrue(ready.await(10, java.util.concurrent.TimeUnit.SECONDS));
      start.countDown();
      var results = new ArrayList<Integer>();
      for (var future : futures) results.add(future.get(15, java.util.concurrent.TimeUnit.SECONDS));
      Collections.sort(results);
      assertEquals(List.of(204, 409), results);
    }
    assertEquals(1, policies.read(owner, library).policyVersion());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND"
                + " action='LIBRARY_REMINDER_POLICY_SAVED'",
            Long.class,
            owner));
  }

  org.springframework.mock.web.MockHttpSession session() {
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, owner));
    return session;
  }

  @Test
  void httpRequiresAuthenticationCsrfAndCompleteBoundedInput() throws Exception {
    String url = "/api/libraries/" + library + "/reminder-policy";
    for (String payload :
        List.of(
            "{\"enabled\":true,\"advanceDays\":1.5,\"policyVersion\":0}",
            "{\"enabled\":true,\"advanceDays\":1,\"policyVersion\":0.5}",
            "{\"enabled\":1,\"advanceDays\":1,\"policyVersion\":0}"))
      mvc.perform(
              put(url)
                  .with(user(owner))
                  .session(session())
                  .with(csrf())
                  .contentType("application/json")
                  .content(payload))
          .andExpect(status().isBadRequest());
    mvc.perform(get(url)).andExpect(status().isUnauthorized());
    mvc.perform(get(url).with(user(owner)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.policyVersion").value(0));
    mvc.perform(
            put(url)
                .with(user(owner))
                .session(session())
                .contentType("application/json")
                .content("{\"enabled\":true,\"advanceDays\":7,\"policyVersion\":0}"))
        .andExpect(status().isForbidden());
    for (String input :
        List.of(
            "{}",
            "{\"enabled\":true,\"advanceDays\":366,\"policyVersion\":0}",
            "{\"enabled\":true,\"advanceDays\":7}"))
      mvc.perform(
              put(url)
                  .with(user(owner))
                  .session(session())
                  .with(csrf())
                  .contentType("application/json")
                  .content(input))
          .andExpect(status().isBadRequest());
    mvc.perform(
            put(url)
                .with(user(owner))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content("{\"enabled\":false,\"advanceDays\":0,\"policyVersion\":0}"))
        .andExpect(status().isNoContent());
  }
}
