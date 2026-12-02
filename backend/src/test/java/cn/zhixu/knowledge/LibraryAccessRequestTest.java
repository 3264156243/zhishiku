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
import cn.zhixu.knowledge.identity.AccountService;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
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

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class LibraryAccessRequestTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ContentRepository repository;
  @Autowired LibraryAccessRequestService requests;
  @Autowired GovernanceService governance;
  @Autowired LibraryPermissionService permissions;
  @Autowired AccountService accounts;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  String owner, employee, manager, other, admin;
  long library, document;
  final List<Long> libraries = new ArrayList<>();
  LibraryAccessRequestService.Issued entry;

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      var url = c.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "ar_owner_" + suffix;
    employee = "ar_employee_" + suffix;
    manager = "ar_manager_" + suffix;
    other = "ar_other_" + suffix;
    admin = "ar_admin_" + suffix;
    for (String name : List.of(owner, employee, manager, other, admin))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          name,
          name,
          name.equals(admin) ? "ADMIN" : "USER");
    library = newLibrary();
    content.member(owner, library, id(manager), "REVIEWER");
    document =
        content.upload(
            owner, library, "原文.txt", ("不可默认读取" + suffix).getBytes(StandardCharsets.UTF_8));
    content.transition(owner, document, 0, "submit");
    content.transition(manager, document, 1, "approve");
    permissions.member(owner, library, id(manager), List.of("READ", "REVIEW", "MANAGE"));
    entry = requests.rotate(owner, library, 0);
  }

  @AfterEach
  void clean() {
    for (long lib : libraries) {
      jdbc.update("DELETE FROM library_access_request WHERE library_id=?", lib);
      jdbc.update("DELETE FROM library_access_entry WHERE library_id=?", lib);
      for (String table :
          List.of(
              "document_provenance_source",
              "document_provenance_library",
              "document_metadata_history",
              "governance_todo_acknowledgement",
              "document_metadata",
              "document_search_chunk",
              "document_text_chunk",
              "revision_text_chunk",
              "document_revision",
              "document_acl",
              "document_task"))
        jdbc.update(
            "DELETE FROM "
                + table
                + " WHERE document_id IN (SELECT id FROM knowledge_document WHERE library_id=?)",
            lib);
      jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", lib);
      jdbc.update("DELETE FROM library_department_grant WHERE library_id=?", lib);
      jdbc.update("DELETE FROM library_member WHERE library_id=?", lib);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", lib);
    }
    jdbc.update(
        "DELETE FROM app_user WHERE username IN (?,?,?,?,?)",
        owner,
        employee,
        manager,
        other,
        admin);
  }

  long id(String name) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
  }

  long newLibrary() {
    long lib = content.createLibrary(owner, "申请测试库", "");
    libraries.add(lib);
    return lib;
  }

  int failure(Runnable call) {
    return assertThrows(ApiException.class, call::run).status;
  }

  LibraryAccessRequestService.Request submit(String user, String... rights) {
    return requests.submit(user, entry.code(), List.of(rights), 3, "工作需要");
  }

  LibraryAccessRequestService.Request approved(String... rights) {
    var req = submit(employee, rights);
    return requests.approve(owner, req.id(), req.version(), List.of(rights), 1, "同意申请范围");
  }

  void expire(long request) {
    jdbc.update(
        "UPDATE library_access_request SET expires_at=? WHERE id=?",
        Timestamp.from(Instant.now().minusSeconds(60)),
        request);
  }

  MockHttpSession session() {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    return session;
  }

  @Test
  void oldLibrariesHaveNoEntryAndPossessionOnlyResolvesMinimalTarget() {
    long untouched = newLibrary();
    assertFalse(requests.entry(owner, untouched).enabled());
    var target = requests.resolve(employee, entry.code());
    assertEquals(library, target.libraryId());
    assertEquals(List.of("READ", "EDIT", "DOWNLOAD"), target.permissions());
    assertTrue(content.libraries(employee).isEmpty());
    assertEquals(404, failure(() -> content.read(employee, document)));
    assertEquals(404, failure(() -> requests.entry(employee, library)));
    assertEquals(404, failure(() -> requests.resolve(employee, "a".repeat(43))));
  }

  @Test
  void codeIsOnlyReturnedOnceStoredAsDigestAndNeverInAudit() {
    String hash =
        jdbc.queryForObject(
            "SELECT code_hash FROM library_access_entry WHERE library_id=?", String.class, library);
    assertEquals(64, hash.length());
    assertNotEquals(entry.code(), hash);
    assertFalse(entry.toString().contains(entry.code()));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE resource_id LIKE ?",
            Long.class,
            "%" + entry.code() + "%"));
  }

  @Test
  void rotationDisableAndExpiryRejectOldCodesWithoutDeletingPendingRequests() {
    var request = submit(employee, "READ");
    var next = requests.rotate(owner, library, entry.version());
    assertEquals(404, failure(() -> requests.resolve(other, entry.code())));
    assertEquals(409, failure(() -> requests.rotate(owner, library, entry.version())));
    requests.disable(owner, library, next.version());
    assertEquals(404, failure(() -> requests.resolve(other, next.code())));
    assertEquals("PENDING", requests.mine(employee, Long.MAX_VALUE).items().getFirst().state());
    requests.approve(owner, request.id(), 0, List.of("READ"), 1, "旧码申请仍独立处理");
    assertEquals(document, content.read(employee, document).id());
  }

  @Test
  void entryExpiryAndArchiveDoNotOpenNewApplications() {
    jdbc.update(
        "UPDATE library_access_entry SET expires_at=? WHERE library_id=?",
        Timestamp.from(Instant.now().minusSeconds(60)),
        library);
    assertFalse(requests.entry(owner, library).enabled());
    assertEquals(404, failure(() -> requests.resolve(employee, entry.code())));
    entry = requests.rotate(owner, library, entry.version());
    long version =
        jdbc.queryForObject(
            "SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
    governance.lifecycle(owner, library, "archive", version);
    assertEquals(404, failure(() -> requests.resolve(employee, entry.code())));
  }

  @Test
  void approvalCanNarrowRightsAndDurationAndExpiryIsImmediate() {
    var request = submit(employee, "READ", "EDIT", "DOWNLOAD");
    var approved =
        requests.approve(owner, request.id(), 0, List.of("READ", "DOWNLOAD"), 1, "仅允许阅读下载一天");
    assertEquals("APPROVED", approved.state());
    assertEquals(List.of("READ", "DOWNLOAD"), approved.grantedPermissions());
    assertEquals("仅允许阅读下载一天", approved.comment());
    assertTrue(repository.canDownload(library, id(employee)));
    assertFalse(repository.has(library, id(employee), "EDIT"));
    assertEquals(document, content.read(employee, document).id());
    expire(request.id());
    assertEquals("EXPIRED", requests.mine(employee, Long.MAX_VALUE).items().getFirst().state());
    assertEquals(404, failure(() -> content.read(employee, document)));
  }

  @Test
  void directReaderReceivesTemporaryDownloadAndFallsBackToReaderAfterExpiry() throws Exception {
    content.member(owner, library, id(employee), "READER", false);
    var approved = approved("READ", "EDIT", "DOWNLOAD");
    assertTrue(repository.canDownload(library, id(employee)));
    assertTrue(repository.has(library, id(employee), "EDIT"));
    mvc.perform(
            post("/api/documents/" + document + "/download")
                .with(user(employee))
                .session(session())
                .with(csrf()))
        .andExpect(status().isOk());
    expire(approved.id());
    assertFalse(repository.canDownload(library, id(employee)));
    assertFalse(repository.has(library, id(employee), "EDIT"));
    assertEquals(document, content.read(employee, document).id());
    assertEquals("READER", repository.role(library, id(employee)));
    mvc.perform(
            post("/api/documents/" + document + "/download")
                .with(user(employee))
                .session(session())
                .with(csrf()))
        .andExpect(status().isForbidden());
  }

  @Test
  void removingPersonalMembershipDoesNotDeleteIndependentApproval() {
    content.member(owner, library, id(employee), "READER", false);
    var approved = approved("READ", "DOWNLOAD");
    content.revoke(owner, library, id(employee));
    assertEquals(document, content.read(employee, document).id());
    assertTrue(repository.canDownload(library, id(employee)));
    assertEquals("APPROVED", requests.mine(employee, Long.MAX_VALUE).items().getFirst().state());
    requests.revoke(owner, approved.id(), approved.version(), "任务结束");
    assertEquals(404, failure(() -> content.read(employee, document)));
  }

  @Test
  void temporaryGrantCannotIncreaseReviewPublishManageOrBypassDocumentAcl() {
    var grant = approved("READ", "EDIT", "DOWNLOAD");
    for (String denied : List.of("REVIEW", "PUBLISH", "MANAGE"))
      assertFalse(repository.has(library, id(employee), denied));
    assertEquals(404, failure(() -> requests.entry(employee, library)));
    governance.access(
        owner, document, true, List.of(id(owner)), repository.metadata(document).version());
    assertEquals(404, failure(() -> content.read(employee, document)));
    assertEquals(
        400,
        failure(() -> requests.submit(other, entry.code(), List.of("READ", "MANAGE"), 1, "越权")));
    assertEquals("APPROVED", grant.state());
  }

  @Test
  void selfApprovalIsForbiddenEvenForSuperAdministrator() {
    var request = submit(admin, "READ");
    assertEquals(
        403, failure(() -> requests.approve(admin, request.id(), 0, List.of("READ"), 1, "自行批准")));
    assertEquals("PENDING", requests.mine(admin, Long.MAX_VALUE).items().getFirst().state());
    assertTrue(
        requests.incoming(admin, Long.MAX_VALUE).items().stream()
            .noneMatch(r -> r.id() == request.id()));
  }

  @Test
  void approvalCannotBroadenRequestOrExtendDurationAndStaleVersionsDoNothing() {
    var request = requests.submit(employee, entry.code(), List.of("READ"), 1, "一天阅读");
    assertEquals(
        400,
        failure(() -> requests.approve(owner, request.id(), 0, List.of("READ", "EDIT"), 1, "升级")));
    assertEquals(
        400, failure(() -> requests.approve(owner, request.id(), 0, List.of("READ"), 2, "延期")));
    assertEquals(409, failure(() -> requests.reject(owner, request.id(), 1, "过期版本")));
    assertEquals("PENDING", requests.mine(employee, Long.MAX_VALUE).items().getFirst().state());
  }

  @Test
  void onlyApplicantWithdrawsAndOnlyCurrentManagerRevokes() {
    var request = submit(employee, "READ");
    assertEquals(404, failure(() -> requests.withdraw(other, request.id(), 0)));
    var ended = requests.withdraw(employee, request.id(), 0);
    assertEquals("WITHDRAWN", ended.state());
    assertEquals(
        409, failure(() -> requests.approve(owner, request.id(), 0, List.of("READ"), 1, "迟到")));
    var approved = approved("READ");
    assertEquals(
        404, failure(() -> requests.revoke(other, approved.id(), approved.version(), "越权")));
    assertEquals(
        "REVOKED", requests.revoke(manager, approved.id(), approved.version(), "撤销已批申请").state());
    assertEquals(
        409, failure(() -> requests.revoke(owner, approved.id(), approved.version(), "重复")));
  }

  @Test
  void onePendingPerLibraryAndAccountPendingLimitAreEnforced() {
    submit(employee, "READ");
    assertEquals(409, failure(() -> submit(employee, "READ")));
    for (int i = 1; i < 20; i++) {
      long lib = newLibrary();
      var code = requests.rotate(owner, lib, 0);
      requests.submit(employee, code.code(), List.of("READ"), 1, "待处理");
    }
    long extra = newLibrary();
    var code = requests.rotate(owner, extra, 0);
    assertEquals(
        409, failure(() -> requests.submit(employee, code.code(), List.of("READ"), 1, "超过上限")));
  }

  @Test
  void accountDisableAndForcedChangeDenyIndirectAccessAndApproval() {
    var approved = approved("READ");
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", employee);
    assertEquals(404, failure(() -> repository.role(library, id(employee))));
    jdbc.update("UPDATE app_user SET must_change_password=FALSE WHERE username=?", employee);
    assertEquals(document, content.read(employee, document).id());
    accounts.enabled(admin, id(employee), false);
    assertEquals(401, failure(() -> content.read(employee, document)));
    assertEquals("APPROVED", approved.state());
  }

  @Test
  void incomingIsScopedExcludesSelfAndStopsAfterManageRevocation() {
    var request = submit(employee, "READ");
    assertEquals(request.id(), requests.incoming(manager, Long.MAX_VALUE).items().getFirst().id());
    assertTrue(requests.incoming(other, Long.MAX_VALUE).items().isEmpty());
    permissions.member(owner, library, id(manager), List.of("READ"));
    assertTrue(requests.incoming(manager, Long.MAX_VALUE).items().isEmpty());
    assertEquals(request.id(), requests.incoming(admin, Long.MAX_VALUE).items().getFirst().id());
    assertEquals(404, failure(() -> requests.list(other, library, "ALL", Long.MAX_VALUE)));
  }

  @Test
  void approvalAndGrantRollbackTogetherWhenAuditFails() {
    var request = submit(employee, "READ", "DOWNLOAD");
    doThrow(new IllegalStateException("fixture audit failure"))
        .when(audit)
        .record(eq(owner), eq("ACCESS_REQUEST_APPROVED"), anyString(), any());
    assertThrows(
        IllegalStateException.class,
        () -> requests.approve(owner, request.id(), 0, List.of("READ", "DOWNLOAD"), 1, "同意"));
    assertEquals("PENDING", requests.mine(employee, Long.MAX_VALUE).items().getFirst().state());
    assertEquals(404, failure(() -> content.read(employee, document)));
  }

  @Test
  void concurrentApproveWithdrawHaveOneWinningStateAndMatchingPermissions() throws Exception {
    var request = submit(employee, "READ");
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var approve =
          pool.submit(
              () -> {
                start.await();
                try {
                  requests.approve(owner, request.id(), 0, List.of("READ"), 1, "同意");
                  return true;
                } catch (ApiException conflict) {
                  assertEquals(409, conflict.status);
                  return false;
                }
              });
      var withdraw =
          pool.submit(
              () -> {
                start.await();
                try {
                  requests.withdraw(employee, request.id(), 0);
                  return true;
                } catch (ApiException conflict) {
                  assertEquals(409, conflict.status);
                  return false;
                }
              });
      start.countDown();
      assertEquals(
          1,
          (approve.get(10, TimeUnit.SECONDS) ? 1 : 0)
              + (withdraw.get(10, TimeUnit.SECONDS) ? 1 : 0));
    }
    var ended = requests.mine(employee, Long.MAX_VALUE).items().getFirst();
    if (ended.state().equals("APPROVED"))
      assertEquals(document, content.read(employee, document).id());
    else assertEquals(404, failure(() -> content.read(employee, document)));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE resource_type='ACCESS_REQUEST' AND"
                + " resource_id=? AND action IN"
                + " ('ACCESS_REQUEST_APPROVED','ACCESS_REQUEST_WITHDRAWN')",
            Long.class,
            Long.toString(request.id())));
  }

  @Test
  void httpRequiresCsrfStrictJsonAndDoesNotExposeCodesOnGet() throws Exception {
    mvc.perform(
            post("/api/access-requests/resolve")
                .with(user(employee))
                .session(session())
                .contentType("application/json")
                .content("{\"code\":\"" + entry.code() + "\"}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            get("/api/libraries/" + library + "/access-entry").with(user(owner)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").doesNotExist());
    mvc.perform(
            post("/api/access-requests")
                .with(user(employee))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(
                    "{\"code\":\""
                        + entry.code()
                        + "\",\"permissions\":[\"READ\"],\"durationDays\":1.5,\"reason\":\"invalid\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post("/api/access-requests")
                .with(user(employee))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(
                    "{\"code\":\""
                        + entry.code()
                        + "\",\"permissions\":[\"READ\"],\"reason\":\"默认一天\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.durationDays").value(1));
    mvc.perform(get("/api/access-requests/mine").with(user(other)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0));
  }

  @Test
  void expiredApprovalInSourceLibraryAlsoHidesDerivedDocument() {
    approved("READ");
    long sourceLibrary = newLibrary();
    content.member(owner, sourceLibrary, id(manager), "REVIEWER");
    long source =
        content.upload(owner, sourceLibrary, "来源.txt", "申请来源的正文".getBytes(StandardCharsets.UTF_8));
    content.transition(owner, source, 0, "submit");
    content.transition(manager, source, 1, "approve");
    var code = requests.rotate(owner, sourceLibrary, 0);
    var req = requests.submit(employee, code.code(), List.of("READ"), 1, "读取来源");
    requests.approve(owner, req.id(), 0, List.of("READ"), 1, "同意来源阅读");
    jdbc.update(
        "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        document,
        sourceLibrary);
    jdbc.update(
        "INSERT INTO"
            + " document_provenance_source(document_id,source_document_id,source_library_id,source_version,dependency_kind)"
            + " VALUES (?,?,?,?,'REQUIRED')",
        document,
        source,
        sourceLibrary,
        repository.metadata(source).version());
    assertEquals(document, content.read(employee, document).id());
    expire(req.id());
    assertEquals(404, failure(() -> content.read(employee, document)));
  }

  @Test
  void revokePreservesExistingPersonalGrantAndApprovalOpinion() {
    content.member(owner, library, id(employee), "READER", false);
    var approved = approved("READ", "DOWNLOAD");
    var revoked = requests.revoke(manager, approved.id(), approved.version(), "临时任务完成");
    assertEquals("同意申请范围", revoked.comment());
    assertEquals("临时任务完成", revoked.revocationComment());
    assertEquals(document, content.read(employee, document).id());
    assertFalse(repository.canDownload(library, id(employee)));
  }

  @Test
  void twoConcurrentSubmissionsCreateOnlyOnePendingRequest() throws Exception {
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var jobs = new ArrayList<Future<Boolean>>();
      for (int i = 0; i < 2; i++)
        jobs.add(
            pool.submit(
                () -> {
                  start.await();
                  try {
                    submit(employee, "READ");
                    return true;
                  } catch (ApiException conflict) {
                    assertEquals(409, conflict.status);
                    return false;
                  }
                }));
      start.countDown();
      int won = 0;
      for (var job : jobs) if (job.get(10, TimeUnit.SECONDS)) won++;
      assertEquals(1, won);
    }
    assertEquals(1, requests.mine(employee, Long.MAX_VALUE).items().size());
  }
}
