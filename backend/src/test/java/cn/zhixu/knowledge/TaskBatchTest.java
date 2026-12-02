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
import cn.zhixu.knowledge.processing.*;
import cn.zhixu.knowledge.storage.LocalObjectStore;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class TaskBatchTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired DocumentImportService imports;
  @Autowired TaskService tasks;
  @Autowired TaskBatchService batches;
  @Autowired LocalObjectStore storage;
  @Autowired MockMvc mvc;
  @Autowired PlatformTransactionManager manager;
  @Autowired cn.zhixu.knowledge.notification.WorkspaceSignals signals;
  @Autowired cn.zhixu.knowledge.content.RevisionService revisions;
  @MockitoSpyBean AuditService audit;
  String owner, editor, reader, outsider;
  long library;
  final List<Long> libraries = new ArrayList<>();

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      String url = c.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "batch_owner_" + suffix;
    editor = "batch_edit_" + suffix;
    reader = "batch_read_" + suffix;
    outsider = "batch_out_" + suffix;
    for (String actor : List.of(owner, editor, reader, outsider))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,'USER')",
          actor,
          actor);
    library = content.createLibrary(owner, "处理批次专项", "");
    libraries.add(library);
    content.member(owner, library, id(editor), "EDITOR");
    content.member(owner, library, id(reader), "READER");
  }

  @AfterEach
  void clean() {
    reset(audit);
    jdbc.update(
        "DELETE FROM workspace_notification_read WHERE user_id IN (SELECT id FROM app_user WHERE"
            + " username IN (?,?,?,?))",
        owner,
        editor,
        reader,
        outsider);
    for (long lib : libraries) {
      var keys =
          jdbc.queryForList(
              "SELECT object_key FROM knowledge_document WHERE library_id=?", String.class, lib);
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
            lib);
      jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", lib);
      jdbc.update("DELETE FROM library_member WHERE library_id=?", lib);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", lib);
      keys.stream().filter(Objects::nonNull).forEach(storage::remove);
    }
    jdbc.update(
        "DELETE FROM app_user WHERE username IN (?,?,?,?)", owner, editor, reader, outsider);
  }

  long id(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  long queued(String actor, long lib) throws Exception {
    long document =
        imports.submit(
            actor,
            lib,
            new MockMultipartFile(
                "file",
                UUID.randomUUID() + ".pdf",
                "application/pdf",
                ("%PDF-isolated-fixture-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)));
    return jdbc.queryForObject(
        "SELECT id FROM document_task WHERE document_id=?", Long.class, document);
  }

  long queued() throws Exception {
    return queued(editor, library);
  }

  TaskService.Lease claim(long task) {
    // Other suites leave queued fixtures in the shared disposable database.
    // Defer them only within this transaction, exercise the real claim, then restore timestamps.
    return new TransactionTemplate(manager)
        .execute(
            status -> {
              var rows =
                  jdbc.query(
                      "SELECT id,next_attempt_at,lease_until FROM document_task WHERE id<>? AND"
                          + " ((state IN ('QUEUED','RETRY_WAIT') AND"
                          + " next_attempt_at<=CURRENT_TIMESTAMP(6)) OR (state='RUNNING' AND"
                          + " lease_until<CURRENT_TIMESTAMP(6))) FOR UPDATE",
                      (row, index) ->
                          new Object[] {row.getLong(1), row.getTimestamp(2), row.getTimestamp(3)},
                      task);
              var future = java.sql.Timestamp.from(java.time.Instant.now().plusSeconds(3600));
              for (var row : rows)
                jdbc.update(
                    "UPDATE document_task SET next_attempt_at=?,lease_until=? WHERE id=?",
                    future,
                    future,
                    row[0]);
              try {
                var lease = tasks.claim();
                assertNotNull(lease);
                assertEquals(task, lease.id());
                return lease;
              } finally {
                for (var row : rows)
                  jdbc.update(
                      "UPDATE document_task SET next_attempt_at=?,lease_until=? WHERE id=?",
                      row[1],
                      row[2],
                      row[0]);
              }
            });
  }

  TaskBatchService.Batch request(String action, long... ids) {
    return new TaskBatchService.Batch(
        action, Arrays.stream(ids).mapToObj(id -> new TaskBatchService.Item(id, 0L)).toList());
  }

  String state(long task) {
    return jdbc.queryForObject("SELECT state FROM document_task WHERE id=?", String.class, task);
  }

  long audits(String action) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action=?", Long.class, editor, action);
  }

  TaskService.Task view(String actor, long task) {
    return tasks.list(actor).stream().filter(t -> t.id() == task).findFirst().orElseThrow();
  }

  @Test
  void cancelThenRetryMaintainsTargetStateAuditAndVersions() throws Exception {
    long a = queued(), b = queued();
    assertTrue(
        batches.execute(editor, request("cancel", a, b)).stream()
            .allMatch(r -> r.state().equals("SUCCEEDED")));
    assertEquals("CANCELLED", state(a));
    assertEquals(2, audits("PARSE_CANCELLED"));
    var retry =
        new TaskBatchService.Batch(
            "retry", List.of(new TaskBatchService.Item(a, 1L), new TaskBatchService.Item(b, 1L)));
    assertTrue(batches.execute(editor, retry).stream().allMatch(r -> r.status() == 200));
    assertEquals("QUEUED", state(a));
    assertEquals(2, audits("PARSE_RETRIED"));
    assertEquals(
        2, jdbc.queryForObject("SELECT version FROM document_task WHERE id=?", Long.class, a));
    assertEquals(
        "QUEUED",
        jdbc.queryForObject(
            "SELECT d.parse_state FROM knowledge_document d JOIN document_task t ON"
                + " t.document_id=d.id WHERE t.id=?",
            String.class,
            a));
  }

  @Test
  void mixedVersionsAndHiddenTargetsDoNotRollbackSuccessfulItems() throws Exception {
    long a = queued(), b = queued();
    jdbc.update("UPDATE document_task SET version=1 WHERE id=?", b);
    long foreign = content.createLibrary(outsider, "无权资料库", "");
    libraries.add(foreign);
    long secret = queued(outsider, foreign);
    var result = batches.execute(editor, request("cancel", a, b, secret));
    assertEquals(
        List.of(200, 409, 404), result.stream().map(TaskBatchService.Outcome::status).toList());
    assertEquals("CANCELLED", state(a));
    assertEquals("QUEUED", state(b));
    assertEquals("QUEUED", state(secret));
    assertFalse(result.toString().contains("无权资料库"));
    assertEquals(1, audits("PARSE_CANCELLED"));
  }

  @Test
  void replayCannotApplyTwice() throws Exception {
    long a = queued();
    var request = request("cancel", a);
    assertEquals(200, batches.execute(editor, request).getFirst().status());
    assertEquals(409, batches.execute(editor, request).getFirst().status());
    assertEquals(1, audits("PARSE_CANCELLED"));
  }

  @Test
  void invalidBatchIsRejectedBeforeAnyMutation() throws Exception {
    long a = queued();
    var item = new TaskBatchService.Item(a, 0L);
    var invalid =
        Arrays.asList(
            null,
            new TaskBatchService.Batch("delete", List.of(item)),
            new TaskBatchService.Batch("cancel", null),
            new TaskBatchService.Batch("cancel", List.of()),
            new TaskBatchService.Batch("cancel", List.of(item, item)),
            new TaskBatchService.Batch("cancel", Arrays.asList(item, null)),
            new TaskBatchService.Batch("cancel", List.of(item, new TaskBatchService.Item(-1L, 0L))),
            new TaskBatchService.Batch(
                "cancel", List.of(item, new TaskBatchService.Item(999L, -1L))),
            new TaskBatchService.Batch(
                "cancel",
                java.util.stream.LongStream.range(1, 22)
                    .mapToObj(n -> new TaskBatchService.Item(n, 0L))
                    .toList()));
    for (var request : invalid)
      assertEquals(
          400, assertThrows(ApiException.class, () -> batches.execute(editor, request)).status);
    assertEquals("QUEUED", state(a));
    assertEquals(0, audits("PARSE_CANCELLED"));
  }

  @Test
  void exactlyTwentyItemsAreAllowed() throws Exception {
    long[] ids = new long[20];
    for (int i = 0; i < 20; i++) ids[i] = queued();
    assertEquals(
        20,
        batches.execute(editor, request("cancel", ids)).stream()
            .filter(r -> r.status() == 200)
            .count());
  }

  @Test
  void readerAndRevokedMembersCannotManageTasks() throws Exception {
    long a = queued();
    assertEquals(404, batches.execute(reader, request("cancel", a)).getFirst().status());
    content.revoke(owner, library, id(editor));
    assertEquals(404, batches.execute(editor, request("cancel", a)).getFirst().status());
    assertEquals("QUEUED", state(a));
  }

  @Test
  void restrictedDocumentsAreHiddenEvenFromOtherEditors() throws Exception {
    long a = queued();
    jdbc.update(
        "UPDATE knowledge_document SET restricted=TRUE WHERE id=(SELECT document_id FROM"
            + " document_task WHERE id=?)",
        a);
    assertEquals(404, batches.execute(editor, request("cancel", a)).getFirst().status());
    assertTrue(tasks.list(editor).isEmpty());
  }

  @Test
  void pureReviewPermissionDoesNotExposeWriteButtons() throws Exception {
    long a = queued();
    jdbc.update(
        "UPDATE library_member SET member_role='REVIEWER',can_edit=FALSE,can_review=TRUE WHERE"
            + " library_id=? AND user_id=?",
        library,
        id(reader));
    assertFalse(view(reader, a).canCancel());
    assertEquals(403, batches.execute(reader, request("cancel", a)).getFirst().status());
    jdbc.update(
        "UPDATE library_member SET can_edit=TRUE WHERE library_id=? AND user_id=?",
        library,
        id(reader));
    assertTrue(view(reader, a).canCancel());
    assertEquals(200, batches.execute(reader, request("cancel", a)).getFirst().status());
  }

  @Test
  void archivedLibraryAllowsCancellationButNotRetry() throws Exception {
    long a = queued();
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertTrue(view(editor, a).canCancel());
    assertEquals(200, batches.execute(editor, request("cancel", a)).getFirst().status());
    assertFalse(view(editor, a).canRetry());
    assertEquals(
        409,
        batches
            .execute(
                editor,
                new TaskBatchService.Batch("retry", List.of(new TaskBatchService.Item(a, 1L))))
            .getFirst()
            .status());
  }

  @Test
  void auditFailureRollsBackOnlyAffectedItemAndStopsLaterWork() throws Exception {
    long a = queued(), b = queued(), c = queued();
    var counter = new AtomicInteger();
    doAnswer(
            call -> {
              if (counter.incrementAndGet() == 2)
                throw new IllegalStateException("isolated audit failure");
              return call.callRealMethod();
            })
        .when(audit)
        .record(eq(editor), eq("PARSE_CANCELLED"), anyString(), any());
    var result = batches.execute(editor, request("cancel", a, b, c));
    assertEquals(
        List.of("SUCCEEDED", "UNKNOWN", "NOT_ATTEMPTED"),
        result.stream().map(TaskBatchService.Outcome::state).toList());
    assertEquals("CANCELLED", state(a));
    assertEquals("QUEUED", state(b));
    assertEquals("QUEUED", state(c));
    assertEquals(1, audits("PARSE_CANCELLED"));
    assertFalse(result.toString().contains("isolated audit failure"));
  }

  @Test
  void identityChangeDuringBatchRollsBackCurrentAndStopsLaterItems() throws Exception {
    long a = queued(), b = queued(), c = queued();
    var counter = new AtomicInteger();
    doAnswer(
            call -> {
              call.callRealMethod();
              if (counter.incrementAndGet() == 2) {
                var separate = new TransactionTemplate(manager);
                separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                separate.executeWithoutResult(
                    status ->
                        jdbc.update(
                            "UPDATE app_user SET auth_version=auth_version+1 WHERE username=?",
                            editor));
              }
              return null;
            })
        .when(audit)
        .record(eq(editor), eq("PARSE_CANCELLED"), anyString(), any());
    var result = batches.execute(editor, request("cancel", a, b, c));
    assertEquals(
        List.of(200, 401, 503), result.stream().map(TaskBatchService.Outcome::status).toList());
    assertEquals("CANCELLED", state(a));
    assertEquals("QUEUED", state(b));
    assertEquals("QUEUED", state(c));
    assertEquals(1, audits("PARSE_CANCELLED"));
  }

  @Test
  void concurrentBatchesHaveOneWinnerForEachVersion() throws Exception {
    long a = queued();
    try (var pool = Executors.newFixedThreadPool(2)) {
      var gate = new CountDownLatch(1);
      Callable<Integer> action =
          () -> {
            gate.await();
            return batches.execute(editor, request("cancel", a)).getFirst().status();
          };
      var one = pool.submit(action);
      var two = pool.submit(action);
      gate.countDown();
      var statuses =
          new ArrayList<>(List.of(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS)));
      Collections.sort(statuses);
      assertEquals(List.of(200, 409), statuses);
      assertEquals(1, audits("PARSE_CANCELLED"));
    }
  }

  @Test
  void httpEndpointRequiresSessionCsrfAndReturnsPerItemResults() throws Exception {
    long a = queued();
    String body = "{\"action\":\"cancel\",\"items\":[{\"id\":" + a + ",\"version\":0}]}";
    mvc.perform(post("/api/tasks/batch").contentType("application/json").content(body).with(csrf()))
        .andExpect(status().isUnauthorized());
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(
            post("/api/tasks/batch")
                .with(user(editor))
                .session(session)
                .contentType("application/json")
                .content(body))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/tasks/batch")
                .with(user(editor))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].state").value("SUCCEEDED"));
  }

  ParserClient.Result partialResult() {
    return new ParserClient.Result(
        List.of(
            new ParserClient.Segment("第1页", "可读取的第一页", 1, null, null, null),
            new ParserClient.Segment("第3页", "可读取的第三页", 3, null, null, null)),
        List.of(),
        List.of(
            new ParserClient.PageResult(1, "TEXT", null),
            new ParserClient.PageResult(2, "FAILED", "PAGE_ERROR"),
            new ParserClient.PageResult(3, "TEXT", null)));
  }

  long documentFor(long task) {
    return jdbc.queryForObject(
        "SELECT document_id FROM document_task WHERE id=?", Long.class, task);
  }

  @Test
  void partialPageReportPreventsPublishingAndProducesPrivateNotification() throws Exception {
    long task = queued(), document = documentFor(task);
    var lease = claim(task);
    tasks.succeed(lease, partialResult());
    assertEquals("FAILED", state(task));
    var report = tasks.report(editor, task);
    assertTrue(report.collected());
    assertEquals(3, report.pages().size());
    assertEquals("FAILED", report.pages().get(1).state());
    assertTrue(report.task().hasReport());
    assertEquals("FAILED", content.read(editor, document).parseState());
    assertEquals("", content.read(editor, document).content());
    assertEquals(
        409,
        assertThrows(
                ApiException.class,
                () ->
                    content.transition(
                        editor, document, content.read(editor, document).version(), "submit"))
            .status);
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=?",
            Long.class,
            document));
    var notices =
        signals.get(editor).items().stream().filter(n -> "PARSE_RESULT".equals(n.kind())).toList();
    assertEquals(1, notices.size());
    assertFalse(notices.getFirst().read());
    assertFalse(
        signals.get(reader).items().stream().anyMatch(n -> "PARSE_RESULT".equals(n.kind())));
    signals.markRead(editor, notices.getFirst().key());
    assertTrue(
        signals.get(editor).items().stream()
            .filter(n -> "PARSE_RESULT".equals(n.kind()))
            .findFirst()
            .orElseThrow()
            .read());
  }

  @Test
  void reportAndNotificationAreHiddenAfterRevocation() throws Exception {
    long task = queued();
    tasks.succeed(claim(task), partialResult());
    var notice =
        signals.get(editor).items().stream()
            .filter(n -> "PARSE_RESULT".equals(n.kind()))
            .findFirst()
            .orElseThrow();
    content.revoke(owner, library, id(editor));
    assertEquals(404, assertThrows(ApiException.class, () -> tasks.report(editor, task)).status);
    assertTrue(signals.get(editor).items().isEmpty());
    assertEquals(
        404, assertThrows(ApiException.class, () -> signals.markRead(editor, notice.key())).status);
    assertEquals(404, assertThrows(ApiException.class, () -> tasks.report(outsider, task)).status);
  }

  @Test
  void retryClearsOldReportAndNotificationAndIgnoresLateResult() throws Exception {
    long task = queued();
    var old = claim(task);
    tasks.succeed(old, partialResult());
    long version = tasks.report(editor, task).task().version();
    tasks.retry(editor, task, version);
    assertFalse(tasks.report(editor, task).collected());
    assertFalse(
        signals.get(editor).items().stream().anyMatch(n -> "PARSE_RESULT".equals(n.kind())));
    tasks.succeed(old, partialResult());
    assertEquals("QUEUED", state(task));
    assertFalse(tasks.report(editor, task).collected());
    var current = claim(task);
    tasks.succeed(
        current,
        new ParserClient.Result(
            List.of(new ParserClient.Segment("第1页", "恢复后的完整正文", 1, null, null, null)),
            List.of(),
            List.of(new ParserClient.PageResult(1, "TEXT", null))));
    assertEquals("SUCCEEDED", state(task));
    assertEquals("READY", content.read(editor, documentFor(task)).parseState());
    assertTrue(
        signals.get(editor).items().stream()
            .anyMatch(n -> "PARSE_RESULT".equals(n.kind()) && n.detail().contains("解析完成")));
  }

  @Test
  void blankPdfHasReportAndCanEnterReviewWithoutInventedBody() throws Exception {
    long task = queued();
    tasks.succeed(
        claim(task),
        new ParserClient.Result(
            List.of(), List.of(), List.of(new ParserClient.PageResult(1, "NO_TEXT", null))));
    long document = documentFor(task);
    var doc = content.read(editor, document);
    assertEquals("READY", doc.parseState());
    assertEquals("", doc.content());
    content.transition(editor, document, doc.version(), "submit");
    assertEquals("PENDING", content.read(editor, document).status());
  }

  @Test
  void auditFailureRollsBackPageReportAndTargetAndNotice() throws Exception {
    long task = queued();
    var lease = claim(task);
    doThrow(new IllegalStateException("isolated audit failure"))
        .when(audit)
        .record(eq("processor"), eq("PARSE_PARTIAL_PAGES"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> tasks.succeed(lease, partialResult()));
    assertEquals("RUNNING", state(task));
    assertFalse(tasks.report(editor, task).collected());
    assertFalse(
        signals.get(editor).items().stream().anyMatch(n -> "PARSE_RESULT".equals(n.kind())));
  }

  @Test
  void malformedInternalReportCannotMarkTaskReady() throws Exception {
    long task = queued();
    var lease = claim(task);
    var invalid =
        new ParserClient.Result(
            List.of(), List.of(), List.of(new ParserClient.PageResult(1, "TEXT", null)));
    assertThrows(ParserClient.Failure.class, () -> tasks.succeed(lease, invalid));
    assertEquals("RUNNING", state(task));
    assertFalse(tasks.report(editor, task).collected());
  }

  @Test
  void failedRevisionLeavesPublishedOriginalAndIndexUnchanged() throws Exception {
    long document =
        content.upload(editor, library, "已发布.txt", "保留原正文".getBytes(StandardCharsets.UTF_8));
    content.transition(editor, document, 0, "submit");
    content.transition(owner, document, 1, "approve");
    long revision =
        revisions.createFile(
            editor,
            document,
            content.read(editor, document).version(),
            new MockMultipartFile(
                "file",
                "修订.pdf",
                "application/pdf",
                "%PDF-new-revision".getBytes(StandardCharsets.UTF_8)),
            "修订");
    long task =
        jdbc.queryForObject(
            "SELECT id FROM document_task WHERE document_id=? AND revision_number=?",
            Long.class,
            document,
            revision);
    var lease = claim(task);
    tasks.succeed(lease, partialResult());
    assertEquals("PUBLISHED", content.read(reader, document).status());
    assertEquals("保留原正文", content.read(reader, document).content());
    assertEquals("READY", content.read(reader, document).parseState());
    var row =
        revisions.list(editor, document).stream()
            .filter(r -> r.number() == revision)
            .findFirst()
            .orElseThrow();
    assertEquals("FAILED", row.parseState());
    assertThrows(
        ApiException.class,
        () -> revisions.transition(editor, document, revision, row.version(), "submit"));
    assertEquals(
        404, assertThrows(ApiException.class, () -> tasks.report(reader, lease.id())).status);
  }

  @Test
  void reportEndpointRechecksVisibilityAndKeepsLegacyTasksUncollected() throws Exception {
    long task = queued();
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(get("/api/tasks/" + task + "/report")).andExpect(status().isUnauthorized());
    mvc.perform(get("/api/tasks/" + task + "/report").with(user(editor)).session(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.collected").value(false));
    mvc.perform(get("/api/tasks/" + task + "/report").with(user(reader)).session(session))
        .andExpect(status().isNotFound());
  }
}
