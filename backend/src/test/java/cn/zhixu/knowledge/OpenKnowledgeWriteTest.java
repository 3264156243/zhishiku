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
import cn.zhixu.knowledge.integration.*;
import cn.zhixu.knowledge.processing.DocumentImportService;
import cn.zhixu.knowledge.storage.LocalObjectStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class OpenKnowledgeWriteTest {
  @Autowired ApiCredentialService credentials;
  @Autowired OpenKnowledgeWriteService writes;
  @Autowired ContentService content;
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc mvc;
  @Autowired LocalObjectStore storage;
  @MockitoSpyBean AuditService audit;
  @MockitoSpyBean DocumentImportService imports;
  String owner, editor, reviewer;
  long library, other, editorId, reviewerId;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "write_owner_" + suffix;
    editor = "write_editor_" + suffix;
    reviewer = "write_review_" + suffix;
    for (String user : List.of(owner, editor, reviewer))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,'USER')",
          user,
          user);
    editorId = uid(editor);
    reviewerId = uid(reviewer);
    library = content.createLibrary(owner, "写入测试库", "");
    other = content.createLibrary(owner, "隔离库", "");
    content.member(owner, library, editorId, "EDITOR");
    content.member(owner, library, reviewerId, "REVIEWER");
  }

  @AfterEach
  void clean() {
    for (long id : List.of(library, other)) {
      var keys =
          jdbc.queryForList(
              "SELECT object_key FROM knowledge_document WHERE library_id=? AND object_key IS NOT"
                  + " NULL",
              String.class,
              id);
      for (String table :
          List.of(
              "document_task",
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
            id);
      jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", id);
      jdbc.update("DELETE FROM library_member WHERE library_id=?", id);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", id);
      for (String key : keys) storage.remove(key);
    }
    jdbc.update("DELETE FROM app_user WHERE username IN (?,?,?)", owner, editor, reviewer);
  }

  long uid(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  ApiCredentialService.Issued issue(String actor, String... scopes) {
    return credentials.create(
        actor,
        new ApiCredentialService.Settings(
            "写入集成", Set.of(scopes), Set.of(library), Instant.now().plusSeconds(3600)));
  }

  ApiCredentialPrincipal principal(ApiCredentialService.Issued credential) {
    return credentials.authenticate(credential.secret());
  }

  MockMultipartFile file(String body) {
    return new MockMultipartFile(
        "file", "制度.txt", "text/plain", body.getBytes(StandardCharsets.UTF_8));
  }

  String route() {
    return "/api/open/v1/libraries/" + library + "/documents";
  }

  long count(String table) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
  }

  long bytes() {
    return jdbc.queryForObject(
        "SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, library);
  }

  int failure(org.junit.jupiter.api.function.Executable action) {
    return assertThrows(ApiException.class, action).status;
  }

  @Test
  void httpUploadAndReplayReturnOriginalObjectWithoutReadScope() throws Exception {
    var credential = issue(editor, "DOCUMENT_UPLOAD");
    String secret = "Bearer " + credential.secret();
    var first =
        mvc.perform(
                multipart(route())
                    .file(file("企业资料"))
                    .header("Authorization", secret)
                    .header("Idempotency-Key", "request-001"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.apiVersion").value("v1"))
            .andExpect(jsonPath("$.data.status").value("DRAFT"))
            .andExpect(jsonPath("$.data.parseState").value("READY"))
            .andExpect(jsonPath("$.data.replayed").value(false))
            .andReturn();
    assertNull(first.getRequest().getSession(false));
    assertFalse(first.getResponse().getContentAsString().contains("企业资料"));
    long before = bytes();
    mvc.perform(
            multipart(route())
                .file(file("企业资料"))
                .header("Authorization", secret)
                .header("Idempotency-Key", "request-001"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.replayed").value(true));
    assertEquals(before, bytes());
    mvc.perform(get(route()).header("Authorization", secret)).andExpect(status().isForbidden());
  }

  @Test
  void sameKeyRejectsContentFilenameTargetAndOperationChanges() throws Exception {
    var credential = issue(editor, "DOCUMENT_UPLOAD", "DOCUMENT_SUBMIT");
    var p = principal(credential);
    var result = writes.upload(p, library, "identity-01", file("原文"));
    assertEquals(409, failure(() -> writes.upload(p, library, "identity-01", file("替换原文"))));
    assertEquals(
        409,
        failure(
            () ->
                writes.upload(
                    p,
                    library,
                    "identity-01",
                    new MockMultipartFile(
                        "file", "改名.txt", "text/plain", "原文".getBytes(StandardCharsets.UTF_8)))));
    assertEquals(
        409,
        failure(
            () -> writes.transition(p, library, result.documentId(), "identity-01", 0, "submit")));
    content.member(owner, other, editorId, "EDITOR");
    var broad =
        credentials.create(
            editor,
            new ApiCredentialService.Settings(
                "多库",
                Set.of("DOCUMENT_UPLOAD"),
                Set.of(library, other),
                Instant.now().plusSeconds(3600)));
    var both = principal(broad);
    writes.upload(both, library, "identity-02", file("甲"));
    assertEquals(409, failure(() -> writes.upload(both, other, "identity-02", file("甲"))));
  }

  @Test
  void keysAreCaseSensitiveAndIsolatedByCredential() throws Exception {
    var first = issue(editor, "DOCUMENT_UPLOAD");
    var second = issue(editor, "DOCUMENT_UPLOAD");
    long a = writes.upload(principal(first), library, "Request-01", file("甲")).documentId();
    long b = writes.upload(principal(first), library, "request-01", file("乙")).documentId();
    long c = writes.upload(principal(second), library, "Request-01", file("丙")).documentId();
    assertEquals(3, Set.of(a, b, c).size());
  }

  @Test
  void readOnlyCredentialsAndReadersCannotUpload() throws Exception {
    var read = issue(editor, "DOCUMENT_READ");
    assertEquals(
        403, failure(() -> writes.upload(principal(read), library, "reader-01", file("内容"))));
    var write = issue(editor, "DOCUMENT_UPLOAD");
    content.member(owner, library, editorId, "READER");
    assertEquals(
        403, failure(() -> writes.upload(principal(write), library, "reader-01", file("内容"))));
    assertEquals(0, bytes());
  }

  @Test
  void membershipAndScopeAreCheckedBeforeReplay() throws Exception {
    var credential = issue(editor, "DOCUMENT_UPLOAD");
    writes.upload(principal(credential), library, "recheck-01", file("内容"));
    content.revoke(owner, library, editorId);
    assertEquals(
        404,
        failure(() -> writes.upload(principal(credential), library, "recheck-01", file("内容"))));
    assertEquals(
        404, failure(() -> writes.upload(principal(credential), other, "recheck-01", file("内容"))));
  }

  @Test
  void archiveDeletionAndAclBlockReplay() throws Exception {
    var credential = issue(editor, "DOCUMENT_UPLOAD");
    var p = principal(credential);
    long id = writes.upload(p, library, "recheck-02", file("内容")).documentId();
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", id);
    assertEquals(404, failure(() -> writes.upload(p, library, "recheck-02", file("内容"))));
    jdbc.update(
        "UPDATE knowledge_document SET restricted=FALSE,deleted_at=CURRENT_TIMESTAMP WHERE id=?",
        id);
    assertEquals(404, failure(() -> writes.upload(p, library, "recheck-02", file("内容"))));
    jdbc.update("UPDATE knowledge_document SET deleted_at=NULL WHERE id=?", id);
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertEquals(409, failure(() -> writes.upload(p, library, "recheck-02", file("内容"))));
  }

  @Test
  void uploadReplayRetainsOriginalVersionAfterPublication() throws Exception {
    var credential = issue(editor, "DOCUMENT_UPLOAD");
    var p = principal(credential);
    var first = writes.upload(p, library, "original-01", file("资料"));
    content.transition(editor, first.documentId(), 0, "submit");
    content.transition(reviewer, first.documentId(), 1, "approve");
    var replay = writes.upload(p, library, "original-01", file("资料"));
    assertEquals("DRAFT", replay.status());
    assertEquals(0, replay.version());
    assertEquals(first.documentId(), replay.documentId());
  }

  @Test
  void versionedSubmitAndIndependentReviewWorkThroughHttp() throws Exception {
    var author = issue(editor, "DOCUMENT_UPLOAD", "DOCUMENT_SUBMIT");
    var review = issue(reviewer, "DOCUMENT_REVIEW");
    long id = writes.upload(principal(author), library, "flow-upload", file("制度")).documentId();
    String endpoint = route() + "/" + id + "/transition";
    mvc.perform(
            post(endpoint)
                .header("Authorization", "Bearer " + author.secret())
                .header("Idempotency-Key", "flow-submit")
                .contentType("application/json")
                .content("{\"action\":\"submit\",\"version\":0}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("PENDING"))
        .andExpect(jsonPath("$.data.version").value(1));
    mvc.perform(
            post(endpoint)
                .header("Authorization", "Bearer " + review.secret())
                .header("Idempotency-Key", "flow-review")
                .contentType("application/json")
                .content("{\"action\":\"approve\",\"version\":1}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("PUBLISHED"));
    var replay = writes.transition(principal(author), library, id, "flow-submit", 0, "submit");
    assertTrue(replay.replayed());
    assertEquals("PENDING", replay.status());
    assertEquals(1, replay.version());
    assertEquals("PUBLISHED", content.read(editor, id).status());
  }

  @Test
  void staleVersionRejectsAndFailedRequestKeyCanBeRetried() throws Exception {
    var author = issue(editor, "DOCUMENT_UPLOAD", "DOCUMENT_SUBMIT");
    var p = principal(author);
    long id = writes.upload(p, library, "stale-upload", file("内容")).documentId();
    assertEquals(
        409, failure(() -> writes.transition(p, library, id, "stale-submit", 5, "submit")));
    assertFalse(writes.transition(p, library, id, "stale-submit", 0, "submit").replayed());
    assertEquals(
        409, failure(() -> writes.transition(p, library, id, "stale-submit", 1, "submit")));
  }

  @Test
  void selfReviewAndForeignAuthorSubmitAreRejected() throws Exception {
    var author = issue(owner, "DOCUMENT_UPLOAD", "DOCUMENT_SUBMIT", "DOCUMENT_REVIEW");
    var p = principal(author);
    long id = writes.upload(p, library, "self-upload", file("内容")).documentId();
    var reviewerKey = issue(reviewer, "DOCUMENT_SUBMIT");
    assertEquals(
        403,
        failure(
            () ->
                writes.transition(
                    principal(reviewerKey), library, id, "self-foreign", 0, "submit")));
    writes.transition(p, library, id, "self-submit", 0, "submit");
    assertEquals(
        403, failure(() -> writes.transition(p, library, id, "self-review", 1, "approve")));
  }

  @Test
  void submitAndReviewScopesAreIndependent() throws Exception {
    var author = issue(editor, "DOCUMENT_UPLOAD");
    long id = writes.upload(principal(author), library, "scope-upload", file("内容")).documentId();
    assertEquals(
        403,
        failure(
            () -> writes.transition(principal(author), library, id, "scope-submit", 0, "submit")));
    content.transition(editor, id, 0, "submit");
    var wrong = issue(reviewer, "DOCUMENT_SUBMIT");
    assertEquals(
        403,
        failure(
            () -> writes.transition(principal(wrong), library, id, "scope-review", 1, "approve")));
  }

  @Test
  void rejectAllowsAuthorToResubmitAndReviewReplayChecksCurrentRole() throws Exception {
    var author = issue(editor, "DOCUMENT_UPLOAD", "DOCUMENT_SUBMIT");
    var review = issue(reviewer, "DOCUMENT_REVIEW");
    long id = writes.upload(principal(author), library, "reject-upload", file("内容")).documentId();
    writes.transition(principal(author), library, id, "reject-submit", 0, "submit");
    assertEquals(
        "DRAFT",
        writes.transition(principal(review), library, id, "reject-review", 1, "reject").status());
    writes.transition(principal(author), library, id, "reject-again", 2, "submit");
    content.member(owner, library, reviewerId, "EDITOR");
    assertEquals(
        404,
        failure(
            () -> writes.transition(principal(review), library, id, "reject-review", 1, "reject")));
  }

  @Test
  void asyncUploadCreatesOneTaskAndQueuedDocumentCannotSubmit() throws Exception {
    var author = issue(editor, "DOCUMENT_UPLOAD", "DOCUMENT_SUBMIT");
    var p = principal(author);
    var pdf =
        new MockMultipartFile(
            "file",
            "制度.pdf",
            "application/pdf",
            "%PDF-1.7\nfixture".getBytes(StandardCharsets.US_ASCII));
    var first = writes.upload(p, library, "queued-upload", pdf);
    assertEquals("QUEUED", first.parseState());
    assertTrue(writes.upload(p, library, "queued-upload", pdf).replayed());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_task WHERE document_id=?",
            Long.class,
            first.documentId()));
    assertEquals(
        409,
        failure(
            () -> writes.transition(p, library, first.documentId(), "queued-submit", 0, "submit")));
  }

  @Test
  void auditFailureRollsBackDocumentStorageQuotaAndRequest() throws Exception {
    var author = issue(editor, "DOCUMENT_UPLOAD");
    long requests = count("api_write_request");
    long objects;
    try (var files = Files.list(storage.path("0".repeat(32)).getParent())) {
      objects = files.count();
    }
    doThrow(new ApiException(503, "审计不可用"))
        .when(audit)
        .record(eq(editor), eq("API_V1_DOCUMENT_WRITTEN"), eq("API_CREDENTIAL"), anyString());
    assertEquals(
        503,
        failure(
            () ->
                writes.upload(
                    principal(author), library, "rollback-upload", file("长资料".repeat(60000)))));
    assertEquals(0, bytes());
    assertEquals(requests, count("api_write_request"));
    try (var files = Files.list(storage.path("0".repeat(32)).getParent())) {
      assertEquals(objects, files.count());
    }
    reset(audit);
    assertFalse(
        writes
            .upload(principal(author), library, "rollback-upload", file("长资料".repeat(60000)))
            .replayed());
  }

  @Test
  void auditFailureRollsBackTransitionAndIdempotencyRecord() throws Exception {
    var author = issue(editor, "DOCUMENT_UPLOAD", "DOCUMENT_SUBMIT");
    var p = principal(author);
    long id = writes.upload(p, library, "atomic-upload", file("内容")).documentId();
    doThrow(new ApiException(503, "审计不可用"))
        .when(audit)
        .record(eq(editor), eq("API_V1_DOCUMENT_WRITTEN"), eq("API_CREDENTIAL"), anyString());
    assertEquals(
        503, failure(() -> writes.transition(p, library, id, "atomic-submit", 0, "submit")));
    assertEquals("DRAFT", content.read(editor, id).status());
    reset(audit);
    assertFalse(writes.transition(p, library, id, "atomic-submit", 0, "submit").replayed());
  }

  @Test
  void checkedIoFailureAfterQueueInsertRollsBackAllState() throws Exception {
    var author = issue(editor, "DOCUMENT_UPLOAD");
    var pdf =
        new MockMultipartFile(
            "file",
            "检查.pdf",
            "application/pdf",
            "%PDF-1.7\nfixture".getBytes(StandardCharsets.US_ASCII));
    long tasks = count("document_task");
    long requests = count("api_write_request");
    doAnswer(
            invocation -> {
              invocation.callRealMethod();
              throw new IOException("fixture failure");
            })
        .when(imports)
        .submit(eq(editor), eq(library), any());
    assertThrows(
        IOException.class, () -> writes.upload(principal(author), library, "io-upload", pdf));
    assertEquals(0, bytes());
    assertEquals(tasks, count("document_task"));
    assertEquals(requests, count("api_write_request"));
  }

  @Test
  void concurrentSameKeyCreatesOneDocumentAndOneQuotaCharge() throws Exception {
    var author = issue(editor, "DOCUMENT_UPLOAD");
    var p = principal(author);
    var pool = Executors.newFixedThreadPool(2);
    var gate = new CountDownLatch(1);
    try {
      Callable<OpenKnowledgeWriteService.Result> operation =
          () -> {
            gate.await();
            return writes.upload(p, library, "parallel-upload", file("并发内容"));
          };
      var first = pool.submit(operation);
      var second = pool.submit(operation);
      gate.countDown();
      var a = first.get(15, TimeUnit.SECONDS);
      var b = second.get(15, TimeUnit.SECONDS);
      assertEquals(a.documentId(), b.documentId());
      assertNotEquals(a.replayed(), b.replayed());
      assertEquals("并发内容".getBytes(StandardCharsets.UTF_8).length, bytes());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void quotaAndInvalidFilesDoNotConsumeKey() throws Exception {
    var author = issue(editor, "DOCUMENT_UPLOAD");
    var p = principal(author);
    jdbc.update("UPDATE knowledge_library SET quota_bytes=1 WHERE id=?", library);
    assertEquals(409, failure(() -> writes.upload(p, library, "capacity-key", file("容量"))));
    jdbc.update("UPDATE knowledge_library SET quota_bytes=1000000 WHERE id=?", library);
    assertFalse(writes.upload(p, library, "capacity-key", file("容量")).replayed());
    assertEquals(409, failure(() -> writes.upload(p, library, "duplicate-key", file("容量"))));
    assertFalse(writes.upload(p, library, "duplicate-key", file("不同内容")).replayed());
    assertEquals(
        400,
        failure(
            () ->
                writes.upload(
                    p,
                    library,
                    "invalid-key",
                    new MockMultipartFile(
                        "file", "错误.txt", "text/plain", new byte[] {(byte) 0xff}))));
    assertEquals(
        415,
        failure(
            () ->
                writes.upload(
                    p,
                    library,
                    "invalid-key",
                    new MockMultipartFile(
                        "file", "错误.exe", "application/octet-stream", new byte[] {1}))));
    assertFalse(writes.upload(p, library, "invalid-key", file("正常内容")).replayed());
  }

  @Test
  void strictHttpFieldsKeysAndTypesReturnVersionedErrors() throws Exception {
    var author = issue(editor, "DOCUMENT_UPLOAD", "DOCUMENT_SUBMIT");
    String token = "Bearer " + author.secret();
    for (String key : List.of("short", "空格  invalid", "a".repeat(129)))
      mvc.perform(
              multipart(route())
                  .file(file("内容"))
                  .header("Authorization", token)
                  .header("Idempotency-Key", key))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    mvc.perform(multipart(route()).file(file("内容")).header("Authorization", token))
        .andExpect(status().isBadRequest());
    mvc.perform(
            multipart(route())
                .file(file("内容"))
                .header("Authorization", token)
                .header("Idempotency-Key", "duplicate-a", "duplicate-b"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            multipart(route())
                .file(file("内容"))
                .file(file("内容"))
                .header("Authorization", token)
                .header("Idempotency-Key", "multiple-file"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            multipart(route())
                .file(file("内容"))
                .param("unexpected", "yes")
                .header("Authorization", token)
                .header("Idempotency-Key", "unknown-field"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            multipart(route())
                .header("Authorization", token)
                .header("Idempotency-Key", "missing-file"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.apiVersion").value("v1"));
    for (String body :
        List.of(
            "{}",
            "{",
            "{\"version\":0.0,\"action\":\"submit\"}",
            "{\"version\":0,\"action\":\"submit\",\"extra\":true}",
            "{\"version\":-1,\"action\":\"submit\"}",
            "{\"version\":0,\"action\":\"delete\"}"))
      mvc.perform(
              post(route() + "/1/transition")
                  .header("Authorization", token)
                  .header("Idempotency-Key", "invalid-transition")
                  .contentType("application/json")
                  .content(body))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.apiVersion").value("v1"));
    mvc.perform(
            post(route())
                .header("Authorization", token)
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isUnsupportedMediaType())
        .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));
  }

  @Test
  void revokedCredentialAndOldPrincipalCannotReplay() throws Exception {
    var author = issue(editor, "DOCUMENT_UPLOAD");
    var p = principal(author);
    writes.upload(p, library, "revoked-upload", file("资料"));
    credentials.revoke(editor, author.credential().id(), 0);
    assertEquals(401, failure(() -> writes.upload(p, library, "revoked-upload", file("资料"))));
  }

  @Test
  void sourceLibraryScopeAndSourceExpiryApplyToWritesAndReplay() throws Exception {
    content.member(owner, other, editorId, "EDITOR");
    content.member(owner, other, reviewerId, "REVIEWER");
    long source = content.upload(owner, other, "来源.txt", "来源".getBytes(StandardCharsets.UTF_8));
    content.transition(owner, source, 0, "submit");
    content.transition(reviewer, source, 1, "approve");
    var narrow = issue(editor, "DOCUMENT_UPLOAD", "DOCUMENT_SUBMIT");
    long id = writes.upload(principal(narrow), library, "source-upload", file("派生资料")).documentId();
    jdbc.update("INSERT INTO document_provenance_library VALUES (?,?)", id, other);
    jdbc.update(
        "INSERT INTO document_provenance_source VALUES (?,?,?,2,'REQUIRED')", id, source, other);
    assertEquals(
        404,
        failure(
            () -> writes.transition(principal(narrow), library, id, "source-submit", 0, "submit")));
    assertEquals(
        404,
        failure(() -> writes.upload(principal(narrow), library, "source-upload", file("派生资料"))));
    var broad =
        credentials.create(
            editor,
            new ApiCredentialService.Settings(
                "来源完整",
                Set.of("DOCUMENT_SUBMIT"),
                Set.of(library, other),
                Instant.now().plusSeconds(3600)));
    assertEquals(
        "PENDING",
        writes.transition(principal(broad), library, id, "source-submit", 0, "submit").status());
    jdbc.update(
        "UPDATE document_metadata SET expires_at=TIMESTAMP '2020-01-01 00:00:00' WHERE"
            + " document_id=?",
        source);
    assertEquals(
        404,
        failure(
            () -> writes.transition(principal(broad), library, id, "source-submit", 0, "submit")));
  }

  @Test
  void documentFromAnotherLibraryCannotUseAllowedPath() {
    long id = content.upload(owner, other, "隔离.txt", "内容".getBytes(StandardCharsets.UTF_8));
    var review = issue(owner, "DOCUMENT_SUBMIT");
    assertEquals(
        404,
        failure(
            () ->
                writes.transition(principal(review), library, id, "foreign-submit", 0, "submit")));
  }

  @Test
  void replayAuditFailureKeepsOriginalResultAndDoesNotRepeatWrite() throws Exception {
    var credential = issue(editor, "DOCUMENT_UPLOAD");
    var p = principal(credential);
    long id = writes.upload(p, library, "replay-audit", file("正文")).documentId();
    long originalBytes = bytes();
    doThrow(new ApiException(503, "审计不可用"))
        .when(audit)
        .record(eq(editor), eq("API_V1_WRITE_REPLAYED"), eq("API_CREDENTIAL"), anyString());
    assertEquals(503, failure(() -> writes.upload(p, library, "replay-audit", file("正文"))));
    assertEquals(originalBytes, bytes());
    reset(audit);
    assertEquals(id, writes.upload(p, library, "replay-audit", file("正文")).documentId());
  }

  @Test
  void concurrentTransitionsWithDifferentKeysUseVersionCheck() throws Exception {
    var author = issue(editor, "DOCUMENT_UPLOAD", "DOCUMENT_SUBMIT");
    var p = principal(author);
    long id = writes.upload(p, library, "race-upload", file("正文")).documentId();
    var pool = Executors.newFixedThreadPool(2);
    var gate = new CountDownLatch(1);
    try {
      var first =
          pool.submit(
              () -> {
                gate.await();
                return writes.transition(p, library, id, "race-submit-a", 0, "submit");
              });
      var second =
          pool.submit(
              () -> {
                gate.await();
                return writes.transition(p, library, id, "race-submit-b", 0, "submit");
              });
      gate.countDown();
      int successes = 0, conflicts = 0;
      for (var future : List.of(first, second)) {
        try {
          future.get(15, TimeUnit.SECONDS);
          successes++;
        } catch (ExecutionException failure) {
          assertInstanceOf(ApiException.class, failure.getCause());
          assertEquals(409, ((ApiException) failure.getCause()).status);
          conflicts++;
        }
      }
      assertEquals(1, successes);
      assertEquals(1, conflicts);
      assertEquals(1, content.read(editor, id).version());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void credentialManagementAcceptsSixScopesAndRotationCannotAddWrite() throws Exception {
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    String body =
        "{\"name\":\"全部权限\",\"scopes\":[\"LIBRARY_READ\",\"DOCUMENT_READ\",\"SEARCH\",\"DOCUMENT_UPLOAD\",\"DOCUMENT_SUBMIT\",\"DOCUMENT_REVIEW\"],\"libraryIds\":["
            + library
            + "],\"expiresAt\":\""
            + Instant.now().plusSeconds(3600)
            + "\"}";
    mvc.perform(
            post("/api/api-credentials")
                .with(user(editor))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.credential.scopes.length()").value(6));
    var old = issue(editor, "DOCUMENT_READ");
    assertEquals(
        400,
        failure(
            () ->
                credentials.rotate(
                    editor,
                    old.credential().id(),
                    0,
                    new ApiCredentialService.Settings(
                        "扩大",
                        Set.of("DOCUMENT_READ", "DOCUMENT_UPLOAD"),
                        Set.of(library),
                        Instant.now().plusSeconds(3600)))));
  }
}
