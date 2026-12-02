package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.identity.OffboardingService;
import cn.zhixu.knowledge.identity.OffboardingService.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class OffboardingTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired OffboardingService offboarding;
  @Autowired AccountService accounts;
  @Autowired ContentService content;
  @Autowired ObjectMapper mapper;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  String administrator, source, successor;
  long a, b, from, to;

  @BeforeEach
  void fixture() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      String address = c.getMetaData().getURL();
      assertTrue(
          address.startsWith("jdbc:h2:mem:")
              || address.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    administrator = "off_admin_" + suffix;
    source = "off_source_" + suffix;
    successor = "off_next_" + suffix;
    for (String user : List.of(administrator, source, successor))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          user,
          user,
          user.equals(administrator) ? "ADMIN" : "USER");
    from = accounts.require(source).id();
    to = accounts.require(successor).id();
    a = content.createLibrary(source, "交接A", "");
    b = content.createLibrary(source, "保留B", "");
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM account_offboarding WHERE source_id=?", from);
    jdbc.update("DELETE FROM audit_event WHERE actor IN (?,?,?)", administrator, source, successor);
    jdbc.update("DELETE FROM library_member WHERE library_id IN (?,?)", a, b);
    jdbc.update("DELETE FROM knowledge_library WHERE id IN (?,?)", a, b);
    jdbc.update("DELETE FROM app_user WHERE username IN (?,?,?)", administrator, source, successor);
  }

  Request request(long... libraries) {
    var state = offboarding.snapshot(administrator, from, to);
    return new Request(
        UUID.randomUUID().toString(),
        to,
        state.source().version(),
        state.successor().version(),
        state.libraries().stream()
            .filter(row -> java.util.Arrays.stream(libraries).anyMatch(id -> id == row.id()))
            .map(row -> new Selected(row.id(), row.version()))
            .toList());
  }

  long owner(long library) {
    return jdbc.queryForObject(
        "SELECT owner_id FROM knowledge_library WHERE id=?", Long.class, library);
  }

  @Test
  void selectedLibrariesOnlyAndHistoricalIdentityArePreserved() {
    var result = offboarding.apply(administrator, from, request(a));
    assertEquals(List.of(a), result.libraryIds());
    assertFalse(result.replayed());
    assertEquals(to, owner(a));
    assertEquals(from, owner(b));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM library_member WHERE library_id=? AND user_id=?",
            Integer.class,
            a,
            from));
    assertEquals(
        "OWNER",
        jdbc.queryForObject(
            "SELECT member_role FROM library_member WHERE library_id=? AND user_id=?",
            String.class,
            a,
            to));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM library_member WHERE library_id=? AND user_id=?",
            Integer.class,
            b,
            to));
    assertEquals(401, assertThrows(ApiException.class, () -> accounts.require(source)).status);
    assertEquals(
        source,
        jdbc.queryForObject("SELECT username FROM app_user WHERE id=?", String.class, from));
    assertEquals(
        1L, jdbc.queryForObject("SELECT auth_version FROM app_user WHERE id=?", Long.class, from));
  }

  @Test
  void replayDoesNotDisableOrTransferAgainAndChangedPayloadConflicts() {
    var input = request(a);
    var first = offboarding.apply(administrator, from, input);
    var repeated = offboarding.apply(administrator, from, input);
    assertTrue(repeated.replayed());
    assertEquals(first.completedAt(), repeated.completedAt());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='ACCOUNT_OFFBOARDED'",
            Integer.class,
            administrator));
    assertEquals(
        1L, jdbc.queryForObject("SELECT auth_version FROM app_user WHERE id=?", Long.class, from));
    var changed =
        new Request(
            input.requestId(),
            to,
            input.sourceVersion(),
            input.successorVersion(),
            List.of(new Selected(b, 0)));
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> offboarding.apply(administrator, from, changed))
            .status);
    accounts.enabled(administrator, from, true);
    assertTrue(offboarding.apply(administrator, from, input).replayed());
    assertTrue(accounts.require(source).enabled());
  }

  @Test
  void invalidSecondLibraryRollsBackEverythingBeforeFirstWrite() {
    var input = request(a, b);
    jdbc.update("UPDATE knowledge_library SET version=version+1 WHERE id=?", b);
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> offboarding.apply(administrator, from, input))
            .status);
    assertEquals(from, owner(a));
    assertEquals(from, owner(b));
    assertTrue(accounts.require(source).enabled());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM account_offboarding WHERE source_id=?", Integer.class, from));
  }

  @Test
  void auditFailureRollsBackPermissionsOwnerAndDisabledState() {
    var input = request(a, b);
    doThrow(new IllegalStateException("simulated offboarding audit failure"))
        .when(audit)
        .record(eq(administrator), eq("ACCOUNT_OFFBOARDED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> offboarding.apply(administrator, from, input));
    assertEquals(from, owner(a));
    assertEquals(from, owner(b));
    assertTrue(accounts.require(source).enabled());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM library_member WHERE user_id=?", Integer.class, to));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM account_offboarding WHERE source_id=?", Integer.class, from));
  }

  @Test
  void stoppedSuccessorArchivedLibraryAndStaleIdentityRejectWithoutWrites() {
    var input = request(a);
    accounts.enabled(administrator, to, false);
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> offboarding.apply(administrator, from, input))
            .status);
    accounts.enabled(administrator, to, true);
    var archived = request(a);
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", a);
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> offboarding.apply(administrator, from, archived))
            .status);
    jdbc.update("UPDATE knowledge_library SET state='ACTIVE' WHERE id=?", a);
    var stale = request(a);
    accounts.forceLogout(administrator, from);
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> offboarding.apply(administrator, from, stale))
            .status);
    assertEquals(from, owner(a));
    assertTrue(accounts.require(source).enabled());
  }

  @Test
  void ordinaryAccountsCsrfAndAdministratorSelfProtection() throws Exception {
    var input = request(a);
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    String url = "/api/admin/users/" + from + "/offboarding";
    mvc.perform(get(url).with(user(source)).session(session)).andExpect(status().isForbidden());
    mvc.perform(
            post(url)
                .contentType("application/json")
                .content(mapper.writeValueAsBytes(input))
                .with(user(administrator))
                .session(session))
        .andExpect(status().isForbidden());
    var own = new Request(UUID.randomUUID().toString(), to, 0, 0, List.of(new Selected(a, 0)));
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () -> offboarding.apply(administrator, accounts.require(administrator).id(), own))
            .status);
  }

  @Test
  void simultaneousSameRequestHasOneResultAndOneAudit() throws Exception {
    var input = request(a, b);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var results =
          pool.invokeAll(
              List.of(
                  () -> offboarding.apply(administrator, from, input),
                  () -> offboarding.apply(administrator, from, input)));
      int replays = 0;
      for (var result : results) if (((Result) result.get()).replayed()) replays++;
      assertEquals(1, replays);
      assertEquals(to, owner(a));
      assertEquals(to, owner(b));
      assertEquals(
          1,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM account_offboarding WHERE source_id=?", Integer.class, from));
    }
  }
}
