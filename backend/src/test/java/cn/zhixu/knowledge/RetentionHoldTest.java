package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.storage.LocalObjectStore;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class RetentionHoldTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired GovernanceService governance;
  @Autowired RevisionService revisions;
  @Autowired RetentionHoldService holds;
  @Autowired LocalObjectStore storage;
  @Autowired PlatformTransactionManager manager;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  String owner, editor, reviewer, reader, outsider;
  long library, document;

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      String url = c.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "hold_owner_" + suffix;
    editor = "hold_edit_" + suffix;
    reviewer = "hold_review_" + suffix;
    reader = "hold_read_" + suffix;
    outsider = "hold_out_" + suffix;
    for (String actor : List.of(owner, editor, reviewer, reader, outsider))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          actor,
          actor,
          actor.equals(outsider) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "冻结保留专项", "");
    content.member(owner, library, id(editor), "EDITOR");
    content.member(owner, library, id(reviewer), "REVIEWER");
    content.member(owner, library, id(reader), "READER");
    document = content.upload(editor, library, "制度.txt", bytes("金额100"));
    content.transition(editor, document, 0, "submit");
    content.transition(owner, document, 1, "approve");
    long next = revisions.create(editor, document, version(), "新版.txt", bytes("金额200"), "新版说明");
    revisions.transition(editor, document, next, 0, "submit");
    revisions.transition(owner, document, next, 1, "approve");
  }

  @AfterEach
  void cleanup() {
    reset(audit);
    var objects =
        jdbc.queryForList(
            "SELECT object_key FROM knowledge_document WHERE library_id=?", String.class, library);
    for (String table :
        List.of(
            "document_retention_event",
            "document_retention_hold",
            "document_task",
            "document_edit_lease",
            "document_provenance_source",
            "document_provenance_library",
            "document_metadata_history",
            "document_metadata",
            "document_search_chunk",
            "document_text_chunk",
            "revision_text_chunk",
            "document_revision",
            "document_acl"))
      jdbc.update(
          "DELETE FROM "
              + table
              + " WHERE document_id IN (SELECT id FROM knowledge_document WHERE library_id=?)",
          library);
    jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", library);
    jdbc.update("DELETE FROM library_member WHERE library_id=?", library);
    jdbc.update("DELETE FROM knowledge_library WHERE id=?", library);
    jdbc.update(
        "DELETE FROM app_user WHERE username IN (?,?,?,?,?)",
        owner,
        editor,
        reviewer,
        reader,
        outsider);
    objects.stream().filter(Objects::nonNull).forEach(storage::remove);
  }

  long id(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  long version() {
    return content.read(owner, document).version();
  }

  long used() {
    return jdbc.queryForObject(
        "SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, library);
  }

  RetentionHoldService.State freeze() {
    return holds.set(owner, document, 0, true, "  企业保留原因  ");
  }

  void clear(RevisionService.RetentionPlan plan) {
    revisions.cleanup(owner, document, plan.documentVersion(), plan.keepCount(), plan.candidates());
  }

  long events(String action) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM document_retention_event WHERE document_id=? AND action=?",
        Long.class,
        document,
        action);
  }

  long purged() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM document_revision WHERE document_id=? AND purged_at IS NOT NULL",
        Long.class,
        document);
  }

  @Test
  void freezePreservesContentVersionQuotaAndHistory() {
    long version = version(), used = used();
    assertFalse(holds.get(owner, document).active());
    var state = freeze();
    assertTrue(state.active());
    assertEquals(1, state.version());
    assertEquals("企业保留原因", state.reason());
    assertEquals(owner, state.changedBy());
    assertEquals(version, version());
    assertEquals(used, used());
    assertEquals("金额200", content.read(reader, document).content());
    assertEquals(2, revisions.list(reader, document).size());
    assertTrue(revisions.retention(owner, document, 1).hold().active());
    assertEquals(1, events("HOLD_PLACED"));
  }

  @Test
  void oldPreviewCannotBypassNewFreezeAndRejectedAuditSurvivesRollback() {
    var plan = revisions.retention(owner, document, 1);
    assertEquals(1, plan.candidates().size());
    long used = used();
    freeze();
    assertEquals(409, assertThrows(ApiException.class, () -> clear(plan)).status);
    assertEquals(0, purged());
    assertEquals(used, used());
    var event = holds.history(owner, document, Long.MAX_VALUE).items().getFirst();
    assertEquals("CLEANUP_BLOCKED", event.action());
    assertEquals(owner, event.actor());
    assertEquals("企业保留原因", event.reason());
    assertEquals(1, event.holdVersion());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='RETENTION_CLEANUP_BLOCKED'"
                + " AND resource_id=?",
            Long.class,
            owner,
            String.valueOf(document)));
  }

  @Test
  void releaseRequiresReasonAndAllowsExplicitCleanup() {
    freeze();
    assertEquals(
        400,
        assertThrows(ApiException.class, () -> holds.set(owner, document, 1, false, " ")).status);
    assertFalse(holds.set(owner, document, 1, false, "业务保留结束").active());
    var plan = revisions.retention(owner, document, 1);
    long used = used();
    clear(plan);
    assertEquals(1, purged());
    assertEquals(used - plan.releasedBytes(), used());
    assertEquals("金额200", content.read(reader, document).content());
    assertEquals(
        410, assertThrows(ApiException.class, () -> revisions.preview(reader, document, 1)).status);
    assertEquals(1, events("HOLD_RELEASED"));
  }

  @Test
  void staleAndRepeatedStateChangesAreRejected() {
    freeze();
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> holds.set(owner, document, 0, false, "过期请求"))
            .status);
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> holds.set(owner, document, 1, true, "覆盖原因")).status);
    assertEquals("企业保留原因", holds.get(owner, document).reason());
    assertEquals(1, events("HOLD_PLACED"));
  }

  @Test
  void placingAuditFailureRollsBackStateAndEvent() {
    doThrow(new IllegalStateException("isolated audit failure"))
        .when(audit)
        .record(eq(owner), eq("RETENTION_HOLD_PLACED"), anyString(), any());
    assertThrows(IllegalStateException.class, this::freeze);
    assertEquals(0, holds.get(owner, document).version());
    assertEquals(0, events("HOLD_PLACED"));
  }

  @Test
  void releaseAuditFailureKeepsOriginalProtection() {
    freeze();
    doThrow(new IllegalStateException("isolated audit failure"))
        .when(audit)
        .record(eq(owner), eq("RETENTION_HOLD_RELEASED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> holds.set(owner, document, 1, false, "解除原因"));
    assertTrue(holds.get(owner, document).active());
    assertEquals(0, events("HOLD_RELEASED"));
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> clear(revisions.retention(owner, document, 1)))
            .status);
    assertEquals(0, purged());
  }

  @Test
  void denialAuditFailureNeverAllowsCleanup() {
    freeze();
    var plan = revisions.retention(owner, document, 1);
    doThrow(new IllegalStateException("isolated audit failure"))
        .when(audit)
        .record(eq(owner), eq("RETENTION_CLEANUP_BLOCKED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> clear(plan));
    assertEquals(0, purged());
    assertTrue(holds.get(owner, document).active());
    assertEquals(0, events("CLEANUP_BLOCKED"));
  }

  @Test
  void managementPlusCurrentReadAccessIsRequired() {
    for (String actor : List.of(editor, reviewer, reader, outsider)) {
      assertEquals(404, assertThrows(ApiException.class, () -> holds.get(actor, document)).status);
      assertEquals(
          404,
          assertThrows(ApiException.class, () -> holds.set(actor, document, 0, true, "越权冻结"))
              .status);
    }
    governance.access(owner, document, true, List.of(id(editor)), version());
    assertEquals(404, assertThrows(ApiException.class, () -> holds.get(owner, document)).status);
    assertEquals(0, events("HOLD_PLACED"));
  }

  @Test
  void memberRevocationAndAccountStateInvalidateManagement() {
    jdbc.update(
        "UPDATE library_member SET can_manage=TRUE WHERE library_id=? AND user_id=?",
        library,
        id(editor));
    holds.set(editor, document, 0, true, "提交人管理保留");
    content.revoke(owner, library, id(editor));
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> holds.set(editor, document, 1, false, "撤权后解除"))
            .status);
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    assertEquals(401, assertThrows(ApiException.class, () -> holds.get(owner, document)).status);
  }

  @Test
  void softDeletionAndRestorationDoNotRemoveHold() {
    freeze();
    governance.deleteDocument(owner, document, version());
    assertEquals(404, assertThrows(ApiException.class, () -> content.read(owner, document)).status);
    assertTrue(holds.get(owner, document).active());
    long deletedVersion =
        jdbc.queryForObject(
            "SELECT version FROM knowledge_document WHERE id=?", Long.class, document);
    governance.restoreDocument(owner, document, deletedVersion);
    assertTrue(holds.get(owner, document).active());
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> clear(revisions.retention(owner, document, 1)))
            .status);
  }

  @Test
  void recycledAndArchivedDocumentsCanReceivePreservationProtection() {
    governance.deleteDocument(owner, document, version());
    assertTrue(freeze().active());
    assertFalse(holds.set(owner, document, 1, false, "回收资料保留结束").active());
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertTrue(holds.set(owner, document, 2, true, "归档资料保留").active());
    assertEquals(404, assertThrows(ApiException.class, () -> holds.get(editor, document)).status);
  }

  @Test
  void historyUsesStableBoundedCursor() {
    for (int i = 0; i < 25; i++) holds.set(owner, document, i, i % 2 == 0, "历史原因" + i);
    var first = holds.history(owner, document, Long.MAX_VALUE);
    var second = holds.history(owner, document, first.nextBefore());
    assertEquals(20, first.items().size());
    assertEquals(5, second.items().size());
    assertNull(second.nextBefore());
    assertTrue(
        first.items().stream()
            .noneMatch(a -> second.items().stream().anyMatch(b -> a.id() == b.id())));
  }

  @Test
  void concurrentFreezeHasOneVersionWinner() throws Exception {
    try (var pool = Executors.newFixedThreadPool(2)) {
      var gate = new CountDownLatch(1);
      Callable<Integer> op =
          () -> {
            gate.await();
            try {
              freeze();
              return 200;
            } catch (ApiException e) {
              return e.status;
            }
          };
      var one = pool.submit(op);
      var two = pool.submit(op);
      gate.countDown();
      var results =
          new ArrayList<>(List.of(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS)));
      Collections.sort(results);
      assertEquals(List.of(200, 409), results);
      assertEquals(1, events("HOLD_PLACED"));
    }
  }

  @Test
  void cleanupWaitingForCommittedFreezeMustSeeLatestProtection() throws Exception {
    var plan = revisions.retention(owner, document, 1);
    var placed = new CountDownLatch(1);
    var commit = new CountDownLatch(1);
    var started = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var freezing =
          pool.submit(
              () ->
                  new TransactionTemplate(manager)
                      .execute(
                          status -> {
                            freeze();
                            placed.countDown();
                            try {
                              assertTrue(commit.await(10, TimeUnit.SECONDS));
                            } catch (InterruptedException e) {
                              throw new RuntimeException(e);
                            }
                            return true;
                          }));
      assertTrue(placed.await(10, TimeUnit.SECONDS));
      var clearing =
          pool.submit(
              () -> {
                started.countDown();
                try {
                  clear(plan);
                  return 200;
                } catch (ApiException e) {
                  return e.status;
                }
              });
      try {
        assertTrue(started.await(10, TimeUnit.SECONDS));
        assertThrows(TimeoutException.class, () -> clearing.get(150, TimeUnit.MILLISECONDS));
      } finally {
        commit.countDown();
      }
      assertTrue(freezing.get(10, TimeUnit.SECONDS));
      assertEquals(409, clearing.get(10, TimeUnit.SECONDS));
      assertEquals(0, purged());
      assertEquals(1, events("CLEANUP_BLOCKED"));
    } finally {
      commit.countDown();
    }
  }

  @Test
  void endpointRequiresSessionCsrfExplicitVersionAndReason() throws Exception {
    String route = "/api/documents/" + document + "/retention-hold";
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(get(route)).andExpect(status().isUnauthorized());
    mvc.perform(
            post(route)
                .with(user(owner))
                .session(session)
                .contentType("application/json")
                .content("{\"version\":0,\"active\":true,\"reason\":\"保留\"}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(route)
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content("{\"active\":true,\"reason\":\"保留\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post(route)
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content("{\"version\":0,\"active\":true,\"reason\":\"保留\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.active").value(true));
  }
}
