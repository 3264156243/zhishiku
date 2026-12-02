package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.ScopedAuditService;
import cn.zhixu.knowledge.common.ApiException;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;

class ScopedAuditTest extends RetentionHoldTest {
  org.springframework.mock.web.MockHttpSession auditSession() {
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    return session;
  }

  @Autowired ScopedAuditService scoped;
  String auditor;

  @BeforeEach
  void auditor() {
    auditor = "audit_" + UUID.randomUUID().toString().substring(0, 8);
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " (?,'unused','独立审计员','USER')",
        auditor);
  }

  @AfterEach
  void removeAuditor() {
    jdbc.update("DELETE FROM app_user WHERE username=?", auditor);
  }

  void grant() {
    scoped.set(outsider, id(auditor), 0, List.of(library));
  }

  @Test
  void readOnlyScopeDoesNotGrantContentOrManagement() {
    grant();
    freeze();
    assertEquals(
        List.of(library),
        scoped.libraries(auditor).stream().map(ScopedAuditService.Scope::id).toList());
    var events = scoped.events(auditor, library, "retention", Long.MAX_VALUE).items();
    assertEquals("企业保留原因", events.getFirst().get("reason"));
    assertFalse(events.getFirst().containsKey("content"));
    assertEquals(
        404, assertThrows(ApiException.class, () -> content.read(auditor, document)).status);
    assertThrows(ApiException.class, () -> governance.deleteDocument(auditor, document, version()));
    assertThrows(ApiException.class, () -> holds.set(auditor, document, 1, false, "越权解除"));
    assertThrows(ApiException.class, () -> content.member(auditor, library, id(auditor), "EDITOR"));
  }

  @Test
  void administratorNeedsExplicitLifecycleScopeAndOrdinaryMembersCannotGrant() {
    assertFalse(scoped.hasScope(outsider));
    assertEquals(
        404,
        assertThrows(
                ApiException.class,
                () -> scoped.events(outsider, library, "retention", Long.MAX_VALUE))
            .status);
    assertEquals(
        403,
        assertThrows(ApiException.class, () -> scoped.set(owner, id(auditor), 0, List.of(library)))
            .status);
    assertEquals(
        403, assertThrows(ApiException.class, () -> scoped.policy(auditor, id(auditor))).status);
  }

  @Test
  void grantIsAdditiveAndRevocationPreservesExistingContentRights() {
    scoped.set(outsider, id(reader), 0, List.of(library));
    assertTrue(scoped.hasScope(reader));
    assertEquals("金额200", content.read(reader, document).content());
    scoped.set(outsider, id(reader), 1, List.of());
    assertFalse(scoped.hasScope(reader));
    assertEquals("金额200", content.read(reader, document).content());
    assertThrows(
        ApiException.class, () -> scoped.events(reader, library, "operations", Long.MAX_VALUE));
  }

  @Test
  void currentScopeDeniesOtherLibrariesAndDisabledUsers() {
    grant();
    assertEquals(
        404,
        assertThrows(
                ApiException.class,
                () -> scoped.events(auditor, library + 1000, "operations", Long.MAX_VALUE))
            .status);
    jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username=?", auditor);
    assertEquals(401, assertThrows(ApiException.class, () -> scoped.libraries(auditor)).status);
  }

  @Test
  void staleInvalidAndDuplicateGrantsCannotReplacePolicy() {
    grant();
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> scoped.set(outsider, id(auditor), 0, List.of()))
            .status);
    assertThrows(
        ApiException.class, () -> scoped.set(outsider, id(auditor), 1, List.of(library, library)));
    assertThrows(
        ApiException.class, () -> scoped.set(outsider, id(auditor), 1, List.of(library + 100000)));
    assertEquals(List.of(library), scoped.policy(outsider, id(auditor)).libraryIds());
    assertEquals(1, scoped.policy(outsider, id(auditor)).version());
  }

  @Test
  void auditFailureRollsBackPermissionAndRevision() {
    doThrow(new IllegalStateException("synthetic audit outage"))
        .when(audit)
        .record(outsider, "AUDIT_SCOPE_UPDATED", "USER", id(auditor));
    assertThrows(IllegalStateException.class, this::grant);
    reset(audit);
    assertFalse(scoped.hasScope(auditor));
    assertEquals(0, scoped.policy(outsider, id(auditor)).version());
  }

  @Test
  void concurrentPolicySavesHaveOneWinner() throws Exception {
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      Callable<Integer> task =
          () -> {
            try {
              grant();
              return 200;
            } catch (ApiException e) {
              return e.status;
            }
          };
      var results = pool.invokeAll(List.of(task, task));
      assertEquals(Set.of(200, 409), Set.of(results.get(0).get(), results.get(1).get()));
    }
  }

  @Test
  void retentionCursorDoesNotLeakContentAndSurvivesDocumentRecycling() {
    grant();
    for (int i = 0; i < 23; i++) holds.set(owner, document, i, i % 2 == 0, "原因" + i);
    governance.deleteDocument(owner, document, version());
    var first = scoped.events(auditor, library, "retention", Long.MAX_VALUE);
    var second = scoped.events(auditor, library, "retention", first.nextBefore());
    assertEquals(20, first.items().size());
    assertEquals(3, second.items().size());
    assertNull(second.nextBefore());
    var ids = new HashSet<Object>();
    first.items().forEach(r -> assertTrue(ids.add(r.get("id"))));
    second.items().forEach(r -> assertTrue(ids.add(r.get("id"))));
    var op = scoped.events(auditor, library, "operations", Long.MAX_VALUE).items().getFirst();
    assertEquals("DOCUMENT_RECYCLED", op.get("action"));
    assertEquals(owner, op.get("actor"));
    assertFalse(op.containsKey("title"));
    assertFalse(op.containsKey("content"));
    assertThrows(ApiException.class, () -> scoped.events(auditor, library, "invalid", 10));
    assertThrows(ApiException.class, () -> scoped.events(auditor, library, "operations", 0));
  }

  @Test
  void httpGrantNeedsAdministratorCsrfAndValidBody() throws Exception {
    String endpoint = "/api/admin/users/" + id(auditor) + "/audit-access";
    String body = "{\"version\":0,\"libraryIds\":[" + library + "]}";
    mvc.perform(
            put(endpoint)
                .with(user(outsider))
                .session(auditSession())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isForbidden());
    mvc.perform(
            put(endpoint)
                .with(user(owner))
                .session(auditSession())
                .with(csrf())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isForbidden());
    mvc.perform(
            put(endpoint)
                .with(user(outsider))
                .session(auditSession())
                .with(csrf())
                .contentType("application/json")
                .content("{\"libraryIds\":[]}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            put(endpoint)
                .with(user(outsider))
                .session(auditSession())
                .with(csrf())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isOk());
    mvc.perform(get("/api/auth/me").with(user(auditor)).session(auditSession()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.auditReader").value(true));
    mvc.perform(get("/api/admin/audit").with(user(auditor)).session(auditSession()))
        .andExpect(status().isForbidden());
  }
}
