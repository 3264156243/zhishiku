package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.integration.*;
import cn.zhixu.knowledge.model.ModelCallLedger;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.*;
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
class ApiCredentialsTest {
  @Autowired ApiCredentialService credentials;
  @Autowired OpenKnowledgeService open;
  @Autowired OpenConversationService openConversations;
  @Autowired ConversationService conversations;
  @Autowired cn.zhixu.knowledge.conversation.GenerationAttemptService attempts;
  @Autowired ModelCallLedger ledger;
  @Autowired ContentService content;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper mapper;
  @Autowired MockMvc mvc;
  @Autowired PlatformTransactionManager transactions;
  @MockitoSpyBean AuditService audit;
  @MockitoSpyBean cn.zhixu.knowledge.conversation.MockAnswerModel answerModel;
  @MockitoSpyBean Clock clock;
  String owner, reader, outsider;
  long ownerId, readerId, a, b, document;
  Instant time;

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      assertTrue(
          c.getMetaData().getURL().startsWith("jdbc:h2:mem:")
              || c.getMetaData()
                  .getURL()
                  .matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    time = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    doReturn(time).when(clock).instant();
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "api_owner_" + suffix;
    reader = "api_reader_" + suffix;
    outsider = "api_out_" + suffix;
    for (String name : List.of(owner, reader, outsider))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,'USER')",
          name,
          name);
    ownerId = uid(owner);
    readerId = uid(reader);
    a = content.createLibrary(owner, "接口A库", "");
    b = content.createLibrary(owner, "保密B库", "");
    content.member(owner, a, readerId, "REVIEWER");
    content.member(owner, b, readerId, "READER");
    document = publish(a, "差旅标准.txt", "差旅机密内容");
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM model_call WHERE user_id=?", readerId);
    jdbc.update("DELETE FROM model_account_quota WHERE user_id=?", readerId);
    for (long library : List.of(a, b)) {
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
            library);
      jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", library);
      jdbc.update("DELETE FROM library_member WHERE library_id=?", library);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", library);
    }
    jdbc.update("DELETE FROM app_user WHERE username IN (?,?,?)", owner, reader, outsider);
  }

  long uid(String name) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
  }

  long publish(long library, String filename, String body) {
    long id = content.upload(owner, library, filename, body.getBytes(StandardCharsets.UTF_8));
    content.transition(owner, id, 0, "submit");
    content.transition(reader, id, 1, "approve");
    return id;
  }

  ApiCredentialService.Settings settings(Set<String> scopes, Set<Long> libs) {
    return new ApiCredentialService.Settings("检索服务", scopes, libs, time.plusSeconds(3600));
  }

  ApiCredentialService.Issued issue(Set<String> scopes) {
    return credentials.create(reader, settings(scopes, Set.of(a)));
  }

  ApiCredentialService.Issued issue() {
    return issue(ApiCredentialService.SCOPES);
  }

  ApiCredentialPrincipal principal(ApiCredentialService.Issued value) {
    return credentials.authenticate(value.secret());
  }

  int failure(Runnable call) {
    return assertThrows(ApiException.class, call::run).status;
  }

  MockHttpSession session() {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    return session;
  }

  String route(long id) {
    return "/api/open/v1/libraries/" + a + "/documents/" + id;
  }

  @Test
  void issueStoresOnlyDigestAndListNeverReturnsSecret() throws Exception {
    var value = issue();
    assertTrue(value.secret().matches("zk_[a-f0-9]{32}\\.[A-Za-z0-9_-]{43}"));
    String digest =
        jdbc.queryForObject(
            "SELECT secret_hash FROM api_credential WHERE id=?",
            String.class,
            value.credential().id());
    assertEquals(64, digest.length());
    assertFalse(value.secret().contains(digest));
    String listed = mapper.writeValueAsString(credentials.list(reader));
    assertFalse(listed.contains(value.secret().substring(36)));
    assertTrue(listed.contains("••••"));
    assertFalse(mapper.writeValueAsString(audit.recent()).contains(value.secret().substring(36)));
  }

  @Test
  void activeCredentialsRemainManageableAfterManyRevokedRecords() {
    var active = issue();
    for (int index = 0; index < 201; index++) {
      jdbc.update(
          "INSERT INTO"
              + " api_credential(id,user_id,name,secret_hash,account_version,created_at,expires_at,revoked_at)"
              + " VALUES (?,?,?,REPEAT('0',64),0,?,?,?)",
          UUID.randomUUID().toString().replace("-", ""),
          readerId,
          "已撤销凭据",
          java.sql.Timestamp.from(time.plusSeconds(index + 1)),
          java.sql.Timestamp.from(time.plusSeconds(3600)),
          java.sql.Timestamp.from(time));
    }
    var result = credentials.list(reader);
    assertEquals(200, result.size());
    assertEquals(active.credential().id(), result.getFirst().id());
    credentials.revoke(reader, result.getFirst().id(), result.getFirst().version());
    assertEquals(401, failure(() -> principal(active)));
  }

  @Test
  void normalEntryPointsExposeVersionedDtosAndNoSession() throws Exception {
    var value = issue();
    var response =
        mvc.perform(get(route(document)).header("Authorization", "Bearer " + value.secret()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.apiVersion").value("v1"))
            .andExpect(jsonPath("$.data.content").value("差旅机密内容"))
            .andExpect(jsonPath("$.data.contentRevision").value(1))
            .andExpect(jsonPath("$.data.objectKey").doesNotExist())
            .andReturn();
    assertNull(response.getRequest().getSession(false));
    assertTrue(response.getResponse().getHeader("Cache-Control").contains("no-store"));
    assertNotNull(credentials.list(reader).getFirst().lastUsedAt());
  }

  @Test
  void sessionCookiesAndQueryKeysDoNotAuthenticateOpenApi() throws Exception {
    var value = issue();
    mvc.perform(get(route(document)).with(user(reader)).session(session()))
        .andExpect(status().isUnauthorized());
    mvc.perform(get(route(document)).param("api_key", value.secret()))
        .andExpect(status().isUnauthorized());
    mvc.perform(get(route(document)).header("Authorization", "Bearer wrong"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("INVALID_CREDENTIAL"));
    mvc.perform(
            get(route(document))
                .header("Authorization", "Bearer " + value.secret(), "Bearer " + value.secret()))
        .andExpect(status().isUnauthorized());
    mvc.perform(get("/api/libraries").header("Authorization", "Bearer " + value.secret()))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void scopesAreIndependentAndCannotReachAdministration() throws Exception {
    var value = issue(Set.of("LIBRARY_READ"));
    mvc.perform(get("/api/open/v1/libraries").header("Authorization", "Bearer " + value.secret()))
        .andExpect(status().isOk());
    mvc.perform(get(route(document)).header("Authorization", "Bearer " + value.secret()))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("INSUFFICIENT_SCOPE"));
    mvc.perform(
            get("/api/open/v1/search")
                .param("libraryId", "" + a)
                .param("q", "差旅")
                .header("Authorization", "Bearer " + value.secret()))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/libraries")
                .header("Authorization", "Bearer " + value.secret())
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden());
  }

  @Test
  void bearerIdentityDoesNotRotateOrReplaceAnExistingBrowserSession() throws Exception {
    var value = issue();
    var browser = session();
    var context =
        org.springframework.security.core.context.SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
            outsider, null, List.of()));
    browser.setAttribute("SPRING_SECURITY_CONTEXT", context);
    String sessionId = browser.getId();
    mvc.perform(
            get(route(document))
                .session(browser)
                .header("Authorization", "Bearer " + value.secret()))
        .andExpect(status().isOk())
        .andExpect(header().doesNotExist("Set-Cookie"));
    assertEquals(sessionId, browser.getId());
    var preserved =
        (org.springframework.security.core.context.SecurityContext)
            browser.getAttribute("SPRING_SECURITY_CONTEXT");
    assertEquals(outsider, preserved.getAuthentication().getName());
    mvc.perform(get(route(document)).session(browser)).andExpect(status().isUnauthorized());
  }

  @Test
  void libraryGrantRestrictsEvenAnotherCurrentMembership() {
    var p = principal(issue());
    assertEquals(
        List.of(a), open.libraries(p).stream().map(OpenKnowledgeService.Library::id).toList());
    assertEquals(404, failure(() -> open.documents(p, b, null, 20)));
    assertEquals(404, failure(() -> open.search(p, b, "差旅", 1, 20, "exact")));
  }

  @Test
  void removedMembershipHidesLibraryAndMetadata() throws Exception {
    var value = issue();
    var p = principal(value);
    content.revoke(owner, a, readerId);
    assertTrue(open.libraries(p).isEmpty());
    mvc.perform(get(route(document)).header("Authorization", "Bearer " + value.secret()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.data").doesNotExist());
    assertEquals(404, failure(() -> open.search(p, a, "差旅", 1, 20, "exact")));
  }

  @Test
  void documentAclAndDeletedDocumentsStayHiddenInAllReadPaths() {
    var p = principal(issue());
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    assertEquals(404, failure(() -> open.document(p, a, document)));
    assertTrue(open.documents(p, a, null, 20).items().isEmpty());
    assertEquals(0, open.search(p, a, "差旅", 1, 20, "exact").total());
    jdbc.update("INSERT INTO document_acl VALUES (?,?)", document, readerId);
    assertEquals(document, open.document(p, a, document).id());
    jdbc.update(
        "UPDATE knowledge_document SET deleted_at=CURRENT_TIMESTAMP(6) WHERE id=?", document);
    assertEquals(404, failure(() -> open.document(p, a, document)));
  }

  @Test
  void crossLibraryDocumentIdCannotBypassPathGrant() {
    long foreign = content.upload(owner, b, "另一库.txt", "另库正文".getBytes(StandardCharsets.UTF_8));
    var p = principal(issue());
    assertEquals(404, failure(() -> open.document(p, a, foreign)));
  }

  @Test
  void flattenedSourceLibrariesArePartOfCredentialBoundary() {
    jdbc.update("INSERT INTO document_provenance_library VALUES (?,?)", document, b);
    var limited = principal(issue());
    assertEquals(404, failure(() -> open.document(limited, a, document)));
    assertTrue(open.documents(limited, a, null, 20).items().isEmpty());
    assertEquals(0, open.search(limited, a, "差旅", 1, 20, "exact").total());
    var wide =
        principal(credentials.create(reader, settings(ApiCredentialService.SCOPES, Set.of(a, b))));
    assertEquals(document, open.document(wide, a, document).id());
    assertEquals(1, open.search(wide, a, "差旅", 1, 20, "exact").total());
    content.revoke(owner, b, readerId);
    assertEquals(404, failure(() -> open.document(wide, a, document)));
  }

  @Test
  void expiryIsExclusiveAndServerControlled() {
    var value = issue();
    doReturn(time.plusSeconds(3599)).when(clock).instant();
    principal(value);
    doReturn(time.plusSeconds(3600)).when(clock).instant();
    assertEquals(401, failure(() -> principal(value)));
    assertEquals("EXPIRED", credentials.list(reader).getFirst().state());
  }

  @Test
  void disabledMustChangeAndAuthVersionInvalidateCredentials() {
    var value = issue();
    jdbc.update("UPDATE app_user SET enabled=FALSE WHERE id=?", readerId);
    assertEquals(401, failure(() -> principal(value)));
    jdbc.update("UPDATE app_user SET enabled=TRUE,must_change_password=TRUE WHERE id=?", readerId);
    assertEquals(401, failure(() -> principal(value)));
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,auth_version=auth_version+1 WHERE id=?",
        readerId);
    assertEquals(401, failure(() -> principal(value)));
    assertEquals("INVALIDATED", credentials.list(reader).getFirst().state());
  }

  @Test
  void rotationRejectsOldKeyAndNarrowsGrant() {
    var old = issue();
    var next =
        credentials.rotate(reader, old.credential().id(), 0, settings(Set.of("SEARCH"), Set.of(a)));
    assertEquals(401, failure(() -> principal(old)));
    var p = principal(next);
    assertEquals(403, failure(() -> open.document(p, a, document)));
    assertEquals(1, open.search(p, a, "差旅", 1, 20, "exact").total());
    assertEquals(1, next.credential().version());
  }

  @Test
  void staleRotationAndScopeExpansionLeaveOriginalKeyValid() {
    var old = issue(Set.of("SEARCH"));
    assertEquals(
        409,
        failure(
            () ->
                credentials.rotate(
                    reader, old.credential().id(), 2, settings(Set.of("SEARCH"), Set.of(a)))));
    assertEquals(
        400,
        failure(
            () ->
                credentials.rotate(
                    reader,
                    old.credential().id(),
                    0,
                    settings(ApiCredentialService.SCOPES, Set.of(a)))));
    assertEquals(
        400,
        failure(
            () ->
                credentials.rotate(
                    reader, old.credential().id(), 0, settings(Set.of("SEARCH"), Set.of(a, b)))));
    principal(old);
  }

  @Test
  void ownerOnlyManagementAndRevocationAreEnforced() {
    var old = issue();
    String id = old.credential().id();
    assertTrue(credentials.list(outsider).isEmpty());
    assertEquals(404, failure(() -> credentials.revoke(outsider, id, 0)));
    assertEquals(409, failure(() -> credentials.revoke(reader, id, 1)));
    credentials.revoke(reader, id, 0);
    credentials.revoke(reader, id, 0);
    assertEquals(401, failure(() -> principal(old)));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE resource_id=? AND"
                + " action='API_CREDENTIAL_REVOKED'",
            Integer.class,
            id));
    assertEquals(
        409,
        failure(() -> credentials.rotate(reader, id, 1, settings(Set.of("SEARCH"), Set.of(a)))));
  }

  @Test
  void settingsRejectUnownedLibrariesEmptyScopeAndInvalidExpiry() {
    assertEquals(
        404, failure(() -> credentials.create(outsider, settings(Set.of("SEARCH"), Set.of(a)))));
    assertEquals(400, failure(() -> issue(Set.of())));
    assertEquals(400, failure(() -> issue(Set.of("ADMIN"))));
    assertEquals(
        400,
        failure(
            () ->
                credentials.create(
                    reader,
                    new ApiCredentialService.Settings(
                        "服务", Set.of("SEARCH"), Set.of(a), time.plusSeconds(59)))));
    assertEquals(
        400,
        failure(
            () ->
                credentials.create(
                    reader,
                    new ApiCredentialService.Settings(
                        "服务", Set.of("SEARCH"), Set.of(a), time.plus(Duration.ofDays(366))))));
  }

  @Test
  void managementRequiresCsrfAndStrictJsonTypes() throws Exception {
    var request = settings(Set.of("SEARCH"), Set.of(a));
    String body = mapper.writeValueAsString(request);
    mvc.perform(
            post("/api/api-credentials")
                .with(user(reader))
                .session(session())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/api-credentials")
                .with(user(reader))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.secret").isString());
    for (String invalid :
        List.of(
            "{}",
            body.replace("\"scopes\":[\"SEARCH\"]", "\"scopes\":[\"SEARCH\",\"SEARCH\"]"),
            body.replace("\"libraryIds\":[" + a + "]", "\"libraryIds\":[\"" + a + "\"]"),
            body.substring(0, body.length() - 1) + ",\"userId\":1}"))
      mvc.perform(
              post("/api/api-credentials")
                  .with(user(reader))
                  .session(session())
                  .with(csrf())
                  .contentType("application/json")
                  .content(invalid))
          .andExpect(status().isBadRequest());
  }

  @Test
  void v1ErrorsAreStructuredAndUnsupportedInputsCannotWidenSearch() throws Exception {
    var value = issue();
    String bearer = "Bearer " + value.secret();
    for (String url :
        List.of(
            "/api/open/v1/search?q=差旅",
            "/api/open/v1/search?libraryId=abc&q=x",
            "/api/open/v1/search?libraryId=" + a + "&q=x&includeInactive=true",
            "/api/open/v1/search?libraryId=" + a + "&q=x&q=y"))
      mvc.perform(get(url).header("Authorization", bearer))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
          .andExpect(jsonPath("$.apiVersion").value("v1"));
    mvc.perform(get("/api/open/v2/libraries").header("Authorization", bearer))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    mvc.perform(post(route(document)).header("Authorization", bearer))
        .andExpect(status().isNotFound());
    assertEquals(400, failure(() -> open.search(principal(value), a, " ", 1, 20, "exact")));
  }

  @Test
  void documentCursorPaginationIsStableAndBounded() {
    long draft = content.upload(owner, a, "draft.txt", "草稿不可见作者外".getBytes(StandardCharsets.UTF_8));
    long second = publish(a, "差旅第二份.txt", "差旅第二份正文");
    var p = principal(issue());
    var first = open.documents(p, a, null, 1);
    // Reviewer sees drafts using the same rule as the webpage.
    assertEquals(second, first.items().getFirst().id());
    assertEquals(second, first.nextBefore());
    var next = open.documents(p, a, first.nextBefore(), 1);
    assertEquals(draft, next.items().getFirst().id());
    var last = open.documents(p, a, next.nextBefore(), 1);
    assertEquals(document, last.items().getFirst().id());
    assertNull(last.nextBefore());
    assertEquals(400, failure(() -> open.documents(p, a, null, 51)));
    assertEquals(400, failure(() -> open.documents(p, a, 0L, 1)));
  }

  @Test
  void searchUsesCurrentValidityWhileExplicitReadingMatchesWebpage() {
    var p = principal(issue());
    assertEquals(1, open.search(p, a, "差旅", 1, 20, "exact").total());
    jdbc.update(
        "UPDATE document_metadata SET expires_at=? WHERE document_id=?",
        java.sql.Timestamp.from(time.minusSeconds(1)),
        document);
    assertEquals(0, open.search(p, a, "差旅", 1, 20, "exact").total());
    assertEquals(content.read(reader, document).content(), open.document(p, a, document).content());
  }

  @Test
  void auditFailureRollsBackCreateRotateRevokeAndReadUsage() {
    doThrow(new org.springframework.dao.DataAccessResourceFailureException("private failure"))
        .when(audit)
        .record(eq(reader), eq("API_CREDENTIAL_CREATED"), anyString(), any());
    assertThrows(org.springframework.dao.DataAccessException.class, () -> issue());
    assertTrue(credentials.list(reader).isEmpty());
    reset(audit);
    var value = issue();
    for (String action :
        List.of("API_CREDENTIAL_ROTATED", "API_CREDENTIAL_REVOKED", "API_V1_DOCUMENT_READ")) {
      doThrow(new org.springframework.dao.DataAccessResourceFailureException("private failure"))
          .when(audit)
          .record(eq(reader), eq(action), anyString(), any());
      assertThrows(
          org.springframework.dao.DataAccessException.class,
          () -> {
            if (action.equals("API_CREDENTIAL_ROTATED"))
              credentials.rotate(
                  reader, value.credential().id(), 0, settings(Set.of("SEARCH"), Set.of(a)));
            else if (action.equals("API_CREDENTIAL_REVOKED"))
              credentials.revoke(reader, value.credential().id(), 0);
            else open.document(principal(value), a, document);
          });
      reset(audit);
      principal(value);
      assertEquals(0, credentials.list(reader).getFirst().version());
    }
    assertNull(credentials.list(reader).getFirst().lastUsedAt());
  }

  @Test
  void authenticatedFailuresAlsoConsumePersistedRateLimit() throws Exception {
    var value = issue();
    for (int i = 0; i < 60; i++)
      mvc.perform(get("/api/open/v1/missing").header("Authorization", "Bearer " + value.secret()))
          .andExpect(status().isNotFound());
    mvc.perform(get(route(document)).header("Authorization", "Bearer " + value.secret()))
        .andExpect(status().isTooManyRequests())
        .andExpect(header().string("Retry-After", "60"))
        .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
    doReturn(time.plusSeconds(60)).when(clock).instant();
    principal(value);
  }

  @Test
  void staleAuthenticatedPrincipalCannotSurviveRotation() {
    var value = issue();
    var p = principal(value);
    credentials.rotate(reader, value.credential().id(), 0, settings(Set.of("SEARCH"), Set.of(a)));
    assertEquals(401, failure(() -> open.document(p, a, document)));
  }

  @Test
  void concurrentIssuanceRespectsActiveCredentialCap() throws Exception {
    for (int i = 0; i < 19; i++) issue();
    try (var pool = Executors.newFixedThreadPool(2)) {
      var results =
          pool.invokeAll(
              List.<Callable<Integer>>of(
                  () -> {
                    try {
                      issue();
                      return 200;
                    } catch (ApiException e) {
                      return e.status;
                    }
                  },
                  () -> {
                    try {
                      issue();
                      return 200;
                    } catch (ApiException e) {
                      return e.status;
                    }
                  }));
      assertEquals(
          List.of(200, 409),
          results.stream()
              .map(
                  f -> {
                    try {
                      return f.get();
                    } catch (Exception e) {
                      throw new RuntimeException(e);
                    }
                  })
              .sorted()
              .toList());
    }
    assertEquals(20, credentials.list(reader).size());
  }

  @Test
  void concurrentRotationCannotSilentlyOverwriteNewKey() throws Exception {
    var value = issue();
    try (var pool = Executors.newFixedThreadPool(2)) {
      Callable<Integer> rotate =
          () -> {
            try {
              credentials.rotate(
                  reader, value.credential().id(), 0, settings(Set.of("SEARCH"), Set.of(a)));
              return 200;
            } catch (ApiException e) {
              return e.status;
            }
          };
      var results = pool.invokeAll(List.of(rotate, rotate));
      assertEquals(
          List.of(200, 409),
          results.stream()
              .map(
                  f -> {
                    try {
                      return f.get();
                    } catch (Exception e) {
                      throw new RuntimeException(e);
                    }
                  })
              .sorted()
              .toList());
    }
  }

  @Test
  void revokeWaitsForAdmittedOperationThenPreventsFurtherReads() throws Exception {
    var value = issue();
    var p = principal(value);
    var locked = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var read =
          pool.submit(
              () ->
                  new TransactionTemplate(transactions)
                      .execute(
                          status -> {
                            credentials.authorize(p, "DOCUMENT_READ", a);
                            locked.countDown();
                            try {
                              assertTrue(release.await(5, TimeUnit.SECONDS));
                            } catch (InterruptedException e) {
                              throw new RuntimeException(e);
                            }
                            return open.document(p, a, document);
                          }));
      assertTrue(locked.await(5, TimeUnit.SECONDS));
      var revoked = pool.submit(() -> credentials.revoke(reader, value.credential().id(), 0));
      assertThrows(TimeoutException.class, () -> revoked.get(150, TimeUnit.MILLISECONDS));
      release.countDown();
      assertEquals(document, read.get(5, TimeUnit.SECONDS).id());
      revoked.get(5, TimeUnit.SECONDS);
      assertEquals(401, failure(() -> open.document(p, a, document)));
    } finally {
      release.countDown();
    }
  }

  @Test
  void apiGenerationHistoryAndStopRequireOriginalCredentialScopeAndMembership() throws Exception {
    var issued = issue(Set.of("KNOWLEDGE_ASK"));
    var p = principal(issued);
    long id = openConversations.create(p, a, UUID.randomUUID().toString(), "停止权限").id();
    String key = UUID.randomUUID().toString();
    attempts.begin(reader, id, 0, key, "私有问题不得回显", null);
    String route = "/api/open/v1/libraries/" + a + "/conversations/" + id + "/generations";
    mvc.perform(get(route).header("Authorization", "Bearer " + issued.secret()))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.data[0].requestKey").value(key))
        .andExpect(
            content()
                .string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("私有问题"))));
    var other = issue(Set.of("KNOWLEDGE_ASK"));
    assertEquals(404, failure(() -> openConversations.cancel(principal(other), a, id, key)));
    var narrow = issue(Set.of("SEARCH"));
    assertEquals(403, failure(() -> openConversations.generations(principal(narrow), a, id)));
    assertEquals(404, failure(() -> openConversations.cancel(p, b, id, key)));
    mvc.perform(
            post(route + "/" + key + "/cancel")
                .header("Authorization", "Bearer " + issued.secret()))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.data.state").value("CANCEL_REQUESTED"));
    assertEquals("CANCEL_REQUESTED", openConversations.cancel(p, a, id, key).state());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND"
                + " action='GENERATION_CANCEL_REQUESTED'",
            Integer.class,
            reader));
    content.revoke(owner, a, readerId);
    assertEquals(404, failure(() -> openConversations.generations(p, a, id)));
    assertEquals(404, failure(() -> openConversations.cancel(p, a, id, key)));
  }

  @Test
  void apiStopRejectsUnexpectedInputsAndStaleCredentialsWithoutChangingAttempt() throws Exception {
    var issued = issue(Set.of("KNOWLEDGE_ASK"));
    var p = principal(issued);
    long id = openConversations.create(p, a, UUID.randomUUID().toString(), "停止参数").id();
    String key = UUID.randomUUID().toString();
    attempts.begin(reader, id, 0, key, "差旅", null);
    String route = "/api/open/v1/libraries/" + a + "/conversations/" + id + "/generations";
    mvc.perform(
            post(route + "/" + key + "/cancel?force=true")
                .header("Authorization", "Bearer " + issued.secret()))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post(route + "/" + key + "/cancel")
                .header("Authorization", "Bearer " + issued.secret())
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isBadRequest());
    assertEquals(400, failure(() -> openConversations.cancel(p, a, id, "invalid")));
    assertEquals("PREPARING", openConversations.generations(p, a, id).getFirst().state());
    credentials.rotate(reader, p.credentialId(), 0, settings(Set.of("KNOWLEDGE_ASK"), Set.of(a)));
    assertEquals(401, failure(() -> openConversations.cancel(p, a, id, key)));
    assertEquals("PREPARING", attempts.history(reader, id).getFirst().state());
  }

  @Test
  void apiStopAuditFailureRollsBackStateAndExpiredAttemptStopsWithoutCallingModel() {
    var p = principal(issue(Set.of("KNOWLEDGE_ASK")));
    long id = openConversations.create(p, a, UUID.randomUUID().toString(), "停止原子性").id();
    String key = UUID.randomUUID().toString();
    var handle = attempts.begin(reader, id, 0, key, "差旅", null);
    doThrow(new org.springframework.dao.DataIntegrityViolationException("private audit failure"))
        .when(audit)
        .record(eq(reader), eq("API_V1_CONVERSATION_GENERATION_STOPPED"), anyString(), any());
    assertThrows(
        org.springframework.dao.DataAccessException.class,
        () -> openConversations.cancel(p, a, id, key));
    assertEquals("PREPARING", attempts.history(reader, id).getFirst().state());
    reset(audit);
    doReturn(time.plusSeconds(60)).when(clock).instant();
    assertEquals("TIMED_OUT", openConversations.cancel(p, a, id, key).state());
    assertEquals("TIMED_OUT", openConversations.cancel(p, a, id, key).state());
    assertEquals(
        504,
        assertThrows(
                cn.zhixu.knowledge.conversation.GenerationControl.Stopped.class,
                () -> attempts.check(handle))
            .status);
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE conversation_id=?", Long.class, id));
  }

  @Test
  void apiCancellationDuringModelCallRejectsLateResultAndPreservesActualUsage() throws Exception {
    var p = principal(issue(Set.of("KNOWLEDGE_ASK")));
    long id = openConversations.create(p, a, UUID.randomUUID().toString(), "停止并发").id();
    String key = UUID.randomUUID().toString();
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    doAnswer(
            call -> {
              entered.countDown();
              assertTrue(resume.await(10, TimeUnit.SECONDS));
              return "停止后不应写入的合成回答";
            })
        .when(answerModel)
        .answer();
    try (var pool = Executors.newFixedThreadPool(2)) {
      var pending = pool.submit(() -> openConversations.send(p, a, id, 0, key, "差旅"));
      try {
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        assertEquals(
            "CANCEL_REQUESTED",
            pool.submit(() -> openConversations.cancel(p, a, id, key))
                .get(3, TimeUnit.SECONDS)
                .state());
        resume.countDown();
        var failure =
            assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
        assertEquals(409, assertInstanceOf(ApiException.class, failure.getCause()).status);
      } finally {
        resume.countDown();
      }
    }
    assertEquals("CANCELLED", openConversations.generations(p, a, id).getFirst().state());
    assertTrue(openConversations.detail(p, a, id).turns().isEmpty());
    assertEquals(0, openConversations.detail(p, a, id).conversation().version());
    assertEquals(
        "SUCCEEDED",
        jdbc.queryForObject(
            "SELECT state FROM model_call WHERE conversation_id=?", String.class, id));
    assertEquals(409, failure(() -> openConversations.send(p, a, id, 0, key, "差旅")));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE conversation_id=?", Long.class, id));
    reset(answerModel);
    assertEquals(
        1, openConversations.send(p, a, id, 0, UUID.randomUUID().toString(), "差旅").turns().size());
  }

  @Test
  void askApiUsesSeparateScopeAndOnlyItsOwnConversations() throws Exception {
    var ask = issue(Set.of("KNOWLEDGE_ASK"));
    String root = "/api/open/v1/libraries/" + a + "/conversations";
    var created =
        mvc.perform(
                post(root)
                    .header("Authorization", "Bearer " + ask.secret())
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType("application/json")
                    .content("{\"title\":\"差旅 API 咨询\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.apiManaged").value(true))
            .andReturn();
    long id =
        mapper.readTree(created.getResponse().getContentAsByteArray()).at("/data/id").longValue();
    String token = "Bearer " + ask.secret();
    mvc.perform(
            post(root + "/" + id + "/turns")
                .header("Authorization", token)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType("application/json")
                .content("{\"question\":\"差旅\",\"version\":0}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.turns[0].engine").value("mock-v1"))
        .andExpect(jsonPath("$.data.turns[0].evidence[0].documentId").value(document));
    mvc.perform(get(root + "/" + id).header("Authorization", token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.conversation.version").value(1));
    mvc.perform(get(root + "/" + id).header("Authorization", "Bearer " + issue().secret()))
        .andExpect(status().isNotFound());
    mvc.perform(
            get(root + "/" + id)
                .header("Authorization", "Bearer " + issue(Set.of("SEARCH")).secret()))
        .andExpect(status().isForbidden());
    mvc.perform(
            get("/api/open/v1/search?libraryId=" + a + "&q=travel").header("Authorization", token))
        .andExpect(status().isForbidden());
    var privateWeb = conversations.create(reader, a, "网页会话");
    mvc.perform(get(root + "/" + privateWeb.id()).header("Authorization", token))
        .andExpect(status().isNotFound());
    assertTrue(conversations.list(reader).stream().anyMatch(c -> c.id() == id && c.apiManaged()));
    assertEquals(
        409, failure(() -> conversations.send(reader, id, 1, UUID.randomUUID().toString(), "差旅")));
    var turn = conversations.detail(reader, id).turns().getFirst();
    assertEquals(
        409,
        failure(() -> conversations.retry(reader, id, turn.id(), 1, UUID.randomUUID().toString())));
  }

  @Test
  void apiQuestionsAndCreationReplayWithoutDuplicatesOrReuseAfterDeletion() {
    var p = principal(issue(Set.of("KNOWLEDGE_ASK")));
    String create = UUID.randomUUID().toString();
    long id = openConversations.create(p, a, create, "差旅咨询").id();
    assertEquals(
        id, openConversations.create(p, a, create.toUpperCase(Locale.ROOT), " 差旅咨询 ").id());
    assertEquals(409, failure(() -> openConversations.create(p, a, create, "其他主题")));
    String question = UUID.randomUUID().toString();
    var result = openConversations.send(p, a, id, 0, question, "差旅");
    assertEquals(result, openConversations.send(p, a, id, 0, question, " 差旅 "));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE conversation_id=?", Long.class, id));
    assertEquals(409, failure(() -> openConversations.send(p, a, id, 1, question, "其他问题")));
    assertEquals(
        409,
        failure(() -> openConversations.send(p, a, id, 0, UUID.randomUUID().toString(), "差旅")));
    conversations.delete(reader, id);
    assertEquals(404, failure(() -> openConversations.create(p, a, create, "差旅咨询")));
    assertEquals(404, failure(() -> openConversations.detail(p, a, id)));
  }

  @Test
  void askRetrievalFiltersSourceLibrariesAndRedactsHistoricalEvidenceOnRotation() {
    jdbc.update("INSERT INTO document_provenance_library VALUES (?,?)", document, b);
    var narrow = principal(issue(Set.of("KNOWLEDGE_ASK")));
    long limited = openConversations.create(narrow, a, UUID.randomUUID().toString(), "受限会话").id();
    var excluded =
        openConversations
            .send(narrow, a, limited, 0, UUID.randomUUID().toString(), "差旅")
            .turns()
            .getFirst();
    assertEquals(0L, excluded.evidenceAssessment().matchedAtRetrieval());
    assertEquals("NOT_CALLED", excluded.prompt().source());
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE conversation_id=?", Long.class, limited));

    var grant = settings(Set.of("KNOWLEDGE_ASK"), Set.of(a, b));
    var wide = principal(credentials.create(reader, grant));
    long id = openConversations.create(wide, a, UUID.randomUUID().toString(), "带来源会话").id();
    String request = UUID.randomUUID().toString();
    var original = openConversations.send(wide, a, id, 0, request, "差旅").turns().getFirst();
    assertEquals(document, original.evidence().getFirst().documentId());
    assertTrue(original.evidence().getFirst().snippet().contains("机密"));
    var rotated =
        principal(
            credentials.rotate(
                reader, wide.credentialId(), 0, settings(Set.of("KNOWLEDGE_ASK"), Set.of(a))));
    var replay = openConversations.send(rotated, a, id, 0, request, "差旅").turns().getFirst();
    assertEquals(replay, openConversations.detail(rotated, a, id).turns().getFirst());
    assertEquals(original.id(), replay.id());
    assertTrue(replay.evidence().getFirst().unavailable());
    assertNull(replay.evidence().getFirst().snippet());
    assertNull(replay.evidenceAssessment().matchedAtRetrieval());
    assertNotEquals(original.answer(), replay.answer());
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE conversation_id=?", Long.class, id));
    content.revoke(owner, a, readerId);
    assertEquals(404, failure(() -> openConversations.detail(rotated, a, id)));
  }

  @Test
  void askUsesExistingAccountConcurrencyAndDoesNotAdvanceRejectedTurn() {
    var p = principal(issue(Set.of("KNOWLEDGE_ASK")));
    long id = openConversations.create(p, a, UUID.randomUUID().toString(), "配额会话").id();
    jdbc.update("INSERT INTO model_account_quota(user_id,max_concurrent) VALUES (?,1)", readerId);
    var pending = UUID.randomUUID().toString();
    String pendingId =
        ledger.begin(reader, readerId, a, id, pending, "mock-v1", true, null, null, null);
    var next = UUID.randomUUID().toString();
    assertEquals(429, failure(() -> openConversations.send(p, a, id, 0, next, "差旅")));
    assertEquals(0, openConversations.detail(p, a, id).conversation().version());
    assertTrue(openConversations.detail(p, a, id).turns().isEmpty());
    ledger.finish(reader, pendingId, "FAILED", null);
    assertEquals(1, openConversations.send(p, a, id, 0, next, "差旅").turns().size());
  }

  @Test
  void simultaneousQuestionRetriesCreateOnlyOneTurnAndOneLedgerEntry() throws Exception {
    var p = principal(issue(Set.of("KNOWLEDGE_ASK")));
    long id = openConversations.create(p, a, UUID.randomUUID().toString(), "并发会话").id();
    String key = UUID.randomUUID().toString();
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Callable<ConversationService.Detail> send =
          () -> {
            start.await();
            return openConversations.send(p, a, id, 0, key, "差旅");
          };
      var first = pool.submit(send);
      var second = pool.submit(send);
      start.countDown();
      assertEquals(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
    }
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE conversation_id=?", Long.class, id));
    assertEquals(1, openConversations.detail(p, a, id).turns().size());
  }

  @Test
  void openAskReleasesCredentialAndLibraryLocksAndRejectsRotatedPrincipal() throws Exception {
    var grant = settings(Set.of("KNOWLEDGE_ASK"), Set.of(a, b));
    var p = principal(credentials.create(reader, grant));
    long id = openConversations.create(p, a, UUID.randomUUID().toString(), "开放问答并发").id();
    String key = UUID.randomUUID().toString();
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    doAnswer(
            call -> {
              assertFalse(
                  org.springframework.transaction.support.TransactionSynchronizationManager
                      .isActualTransactionActive());
              entered.countDown();
              assertTrue(resume.await(10, TimeUnit.SECONDS));
              return "合成模型回答";
            })
        .when(answerModel)
        .answer();
    try (var pool = Executors.newFixedThreadPool(2)) {
      var pending = pool.submit(() -> openConversations.send(p, a, id, 0, key, "差旅"));
      try {
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        assertEquals(
            429,
            pool.submit(
                    () ->
                        failure(
                            () ->
                                openConversations.send(
                                    p, a, id, 0, UUID.randomUUID().toString(), "差旅")))
                .get(3, TimeUnit.SECONDS));
        pool.submit(() -> content.member(owner, a, readerId, "EDITOR")).get(3, TimeUnit.SECONDS);
        var rotated =
            pool.submit(
                    () ->
                        principal(
                            credentials.rotate(
                                reader,
                                p.credentialId(),
                                0,
                                settings(Set.of("KNOWLEDGE_ASK"), Set.of(a)))))
                .get(3, TimeUnit.SECONDS);
        resume.countDown();
        var failed = assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
        assertEquals(401, assertInstanceOf(ApiException.class, failed.getCause()).status);
        assertTrue(openConversations.detail(rotated, a, id).turns().isEmpty());
        assertEquals(0, openConversations.detail(rotated, a, id).conversation().version());
      } finally {
        resume.countDown();
      }
    }
    assertEquals(
        "SUCCEEDED",
        jdbc.queryForObject(
            "SELECT state FROM model_call WHERE conversation_id=? AND request_key=?",
            String.class,
            id,
            key));
    assertEquals(
        "REJECTED",
        jdbc.queryForObject(
            "SELECT state FROM conversation_generation WHERE conversation_id=? AND request_key=?",
            String.class,
            id,
            key));
  }

  @Test
  void openAskRechecksSourceProvenanceAfterModelReturns() {
    var p = principal(issue(Set.of("KNOWLEDGE_ASK")));
    long id = openConversations.create(p, a, UUID.randomUUID().toString(), "来源变化").id();
    doAnswer(
            call -> {
              jdbc.update("INSERT INTO document_provenance_library VALUES (?,?)", document, b);
              return "不应保存的回答";
            })
        .when(answerModel)
        .answer();
    assertEquals(
        404,
        failure(() -> openConversations.send(p, a, id, 0, UUID.randomUUID().toString(), "差旅")));
    assertTrue(openConversations.detail(p, a, id).turns().isEmpty());
  }

  @Test
  void cooperatingOpenModelStopsWaitingAfterCredentialExpiry() {
    var p = principal(issue(Set.of("KNOWLEDGE_ASK")));
    long id = openConversations.create(p, a, UUID.randomUUID().toString(), "凭据截止").id();
    doAnswer(
            call -> {
              doReturn(time.plus(Duration.ofDays(2))).when(clock).instant();
              cn.zhixu.knowledge.conversation.GenerationControl.check();
              fail("Expired credential must end model wait");
              return null;
            })
        .when(answerModel)
        .answer();
    assertEquals(
        401,
        failure(() -> openConversations.send(p, a, id, 0, UUID.randomUUID().toString(), "差旅")));
    assertTrue(conversations.detail(reader, id).turns().isEmpty());
    assertEquals(
        "FAILED",
        jdbc.queryForObject(
            "SELECT state FROM model_call WHERE conversation_id=?", String.class, id));
  }

  @Test
  void auditFailureRollsBackConversationBindingAndModelCallIsNotRepeated() {
    var p = principal(issue(Set.of("KNOWLEDGE_ASK")));
    var broken = new org.springframework.dao.DataIntegrityViolationException("audit unavailable");
    String creation = UUID.randomUUID().toString();
    doThrow(broken)
        .when(audit)
        .record(
            eq(reader),
            eq("API_V1_CONVERSATION_CREATED"),
            eq("API_CREDENTIAL"),
            eq(p.credentialId()));
    assertThrows(
        org.springframework.dao.DataAccessException.class,
        () -> openConversations.create(p, a, creation, "原子会话"));
    assertTrue(conversations.list(reader).isEmpty());
    doCallRealMethod()
        .when(audit)
        .record(
            eq(reader),
            eq("API_V1_CONVERSATION_CREATED"),
            eq("API_CREDENTIAL"),
            eq(p.credentialId()));
    long id = openConversations.create(p, a, creation, "原子会话").id();
    String question = UUID.randomUUID().toString();
    doThrow(broken)
        .when(audit)
        .record(
            eq(reader),
            eq("API_V1_CONVERSATION_ASKED"),
            eq("API_CREDENTIAL"),
            eq(p.credentialId()));
    assertThrows(
        org.springframework.dao.DataAccessException.class,
        () -> openConversations.send(p, a, id, 0, question, "差旅"));
    assertTrue(openConversations.detail(p, a, id).turns().isEmpty());
    assertEquals(409, failure(() -> openConversations.send(p, a, id, 0, question, "差旅")));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE conversation_id=?", Long.class, id));
  }
}
