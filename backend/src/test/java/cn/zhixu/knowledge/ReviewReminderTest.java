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
import cn.zhixu.knowledge.notification.WorkspaceSignals;
import cn.zhixu.knowledge.storage.LocalObjectStore;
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

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ReviewReminderTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired GovernanceService governance;
  @Autowired RevisionService revisions;
  @Autowired ReviewReminderService reminders;
  @Autowired ReviewWorkflowService workflow;
  @Autowired ReviewQueue queue;
  @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
  @MockitoSpyBean ContentRepository repository;
  @Autowired WorkspaceSignals signals;
  @Autowired LocalObjectStore storage;
  @Autowired MockMvc mvc;
  @MockitoSpyBean Clock clock;
  @MockitoSpyBean AuditService audit;
  String owner, author, reviewer, reader, outsider;
  long library, document;
  final Instant start = Instant.parse("2026-11-17T03:00:00Z");

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      String url = c.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    doReturn(start).when(clock).instant();
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "remind_owner_" + suffix;
    author = "remind_author_" + suffix;
    reviewer = "remind_review_" + suffix;
    reader = "remind_read_" + suffix;
    outsider = "remind_out_" + suffix;
    for (String actor : List.of(owner, author, reviewer, reader, outsider))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          actor,
          actor,
          actor.equals(outsider) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "审核催办专项", "");
    content.member(owner, library, id(author), "EDITOR");
    content.member(owner, library, id(reviewer), "REVIEWER");
    content.member(owner, library, id(reader), "READER");
    document = content.upload(author, library, "待审核.txt", "待审核正文".getBytes(StandardCharsets.UTF_8));
    content.transition(author, document, 0, "submit");
  }

  @AfterEach
  void cleanup() {
    reset(audit, clock, repository);
    var objects =
        jdbc.queryForList(
            "SELECT object_key FROM knowledge_document WHERE library_id=?", String.class, library);
    for (String table :
        List.of(
            "document_review_reminder",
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
        "DELETE FROM workspace_notification_read WHERE user_id IN (SELECT id FROM app_user WHERE"
            + " username IN (?,?,?,?,?))",
        owner,
        author,
        reviewer,
        reader,
        outsider);
    jdbc.update(
        "DELETE FROM app_user WHERE username IN (?,?,?,?,?)",
        owner,
        author,
        reviewer,
        reader,
        outsider);
    objects.stream().filter(Objects::nonNull).forEach(storage::remove);
  }

  long id(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  int rejected(Runnable action) {
    return assertThrows(ApiException.class, action::run).status;
  }

  ReviewWorkflowService.State assign(Long reviewerId) {
    var state = workflow.state(owner, document, 0);
    return workflow.transfer(
        owner, document, 0, state.sourceVersion(), state.assignmentVersion(), reviewerId, "业务分工调整");
  }

  @Test
  void assignedReviewerIsExclusiveAcrossDecisionQueueGuidanceAndReminders() {
    var state = assign(id(reviewer));
    assertTrue(state.canTransfer());
    assertFalse(state.canDecide());
    assertTrue(workflow.state(reviewer, document, 0).canDecide());
    assertTrue(queue.list(owner, "incoming", Long.MAX_VALUE).items().isEmpty());
    assertEquals(1, queue.list(owner, "manage", Long.MAX_VALUE).items().size());
    assertEquals(1, queue.list(reviewer, "incoming", Long.MAX_VALUE).items().size());
    assertEquals(List.of(reviewer), queue.guidance(author, document, 0).reviewers());
    assertEquals(403, rejected(() -> content.transition(owner, document, 1, "approve")));
    assertEquals(403, rejected(() -> content.transition(author, document, 1, "approve")));
    assertEquals(1, reminders.info(author, document, 0).recipients());
    send();
    assertEquals(1, notices(reviewer).size());
    assertTrue(notices(owner).isEmpty());
    content.transition(reviewer, document, 1, "approve");
    assertEquals(1, content.search(reader, "待审核正文").size());
    assertEquals(
        "APPROVE",
        workflow.history(author, document, 0, Long.MAX_VALUE).items().getFirst().action());
  }

  @Test
  void authorCanChooseReviewerOnSubmitAndInvalidChoiceRollsBackState() {
    long other =
        content.upload(author, library, "指定送审.txt", "指定送审正文".getBytes(StandardCharsets.UTF_8));
    for (long invalid : List.of(id(author), id(reader), id(outsider), Long.MAX_VALUE)) {
      assertEquals(
          400, rejected(() -> content.transition(author, other, 0, "submit", null, invalid)));
      assertEquals("DRAFT", content.read(author, other).status());
      assertEquals(0, workflow.state(author, other, 0).assignmentVersion());
      assertTrue(workflow.history(author, other, 0, Long.MAX_VALUE).items().isEmpty());
    }
    content.transition(author, other, 0, "submit", null, id(reviewer));
    assertEquals(id(reviewer), workflow.state(author, other, 0).reviewerId());
    assertEquals(403, rejected(() -> content.transition(owner, other, 1, "approve")));
    content.transition(reviewer, other, 1, "approve");
  }

  @Test
  void reassignmentInvalidatesOldNoticeAndAllowsOnlyNewRecipient() {
    assign(id(reviewer));
    send();
    var old = notices(reviewer).getFirst();
    assign(id(owner));
    assertTrue(notices(reviewer).isEmpty());
    assertTrue(notices(owner).isEmpty());
    assertEquals(404, rejected(() -> signals.markRead(reviewer, old.key())));
    assertTrue(send().sent());
    assertEquals(1, notices(owner).size());
    assertEquals(403, rejected(() -> content.transition(reviewer, document, 1, "approve")));
    content.transition(owner, document, 1, "approve");
  }

  @Test
  void staleTransferAndNonManagerCannotOverwriteAssignment() {
    var old = workflow.state(owner, document, 0);
    assign(id(reviewer));
    assertEquals(
        409,
        rejected(
            () ->
                workflow.transfer(
                    owner,
                    document,
                    0,
                    old.sourceVersion(),
                    old.assignmentVersion(),
                    id(owner),
                    "过期请求")));
    assertEquals(
        403, rejected(() -> workflow.transfer(reviewer, document, 0, 1, 2, id(owner), "无管理权")));
    assertEquals(id(reviewer), workflow.state(author, document, 0).reviewerId());
    assertEquals(2, workflow.history(author, document, 0, Long.MAX_VALUE).items().size());
  }

  @Test
  void revokedReviewerDoesNotFallBackToPublicAndManagerCanRepair() {
    assign(id(reviewer));
    content.revoke(owner, library, id(reviewer));
    var state = workflow.state(owner, document, 0);
    assertFalse(state.reviewerAvailable());
    assertFalse(state.canDecide());
    assertTrue(queue.guidance(author, document, 0).reviewers().isEmpty());
    assertEquals(0, reminders.info(author, document, 0).recipients());
    assertEquals(403, rejected(() -> content.transition(owner, document, 1, "approve")));
    assign(id(owner));
    content.transition(owner, document, 1, "approve");
    assertEquals("PUBLISHED", content.read(reader, document).status());
  }

  @Test
  void reviewAssignmentsDoNotOverrideDocumentAclOrAccountState() {
    assign(id(reviewer));
    governance.access(owner, document, true, List.of(id(author)), 1);
    assertTrue(queue.list(reviewer, "incoming", Long.MAX_VALUE).items().isEmpty());
    assertEquals(404, rejected(() -> workflow.state(reviewer, document, 0)));
    assertEquals(
        404, rejected(() -> workflow.transfer(owner, document, 0, 2, 2, id(owner), "不得绕过白名单")));
    assertEquals(404, rejected(() -> content.transition(reviewer, document, 2, "approve")));
  }

  @Test
  void transferAuditFailureRollsBackAssignmentAndEvent() {
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(owner, "REVIEW_TRANSFERRED", "DOCUMENT", document + ":0");
    assertThrows(IllegalStateException.class, () -> assign(id(reviewer)));
    var state = workflow.state(owner, document, 0);
    assertNull(state.reviewerId());
    assertEquals(1, state.assignmentVersion());
    assertEquals(1, workflow.history(author, document, 0, Long.MAX_VALUE).items().size());
  }

  @Test
  void submissionAuditFailureRollsBackPendingStateAssignmentAndHistory() {
    long other =
        content.upload(author, library, "回滚送审.txt", "回滚送审正文".getBytes(StandardCharsets.UTF_8));
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(author, "DOCUMENT_SUBMIT", "DOCUMENT", other);
    assertThrows(
        IllegalStateException.class,
        () -> content.transition(author, other, 0, "submit", null, id(reviewer)));
    assertEquals("DRAFT", content.read(author, other).status());
    assertEquals(0, workflow.state(author, other, 0).assignmentVersion());
    assertTrue(workflow.history(author, other, 0, Long.MAX_VALUE).items().isEmpty());
  }

  @Test
  void revisionAssignmentIsIndependentAndRejectionCanBeResubmitted() {
    content.transition(reviewer, document, 1, "approve");
    long revision =
        revisions.create(
            author,
            document,
            version(),
            "修订.txt",
            "修订独立审核".getBytes(StandardCharsets.UTF_8),
            "修订说明");
    revisions.transition(author, document, revision, 0, "submit", null, id(owner));
    assertEquals(
        403, rejected(() -> revisions.transition(reviewer, document, revision, 1, "approve")));
    revisions.transition(owner, document, revision, 1, "reject", "请补充说明");
    assertEquals("待审核正文", content.read(reader, document).content());
    revisions.transition(author, document, revision, 2, "submit", null, id(reviewer));
    assertEquals(2, workflow.state(author, document, revision).round());
    revisions.transition(reviewer, document, revision, 3, "approve");
    assertEquals("修订独立审核", content.read(reader, document).content());
    assertEquals(4, workflow.history(author, document, revision, Long.MAX_VALUE).items().size());
  }

  @Test
  void concurrentApproveAndRejectHaveOnlyOneTerminalEventAndMatchingSearch() throws Exception {
    try (var pool = Executors.newFixedThreadPool(2)) {
      var gate = new CountDownLatch(1);
      var approve =
          pool.submit(
              () -> {
                gate.await();
                try {
                  content.transition(reviewer, document, 1, "approve");
                  return 200;
                } catch (ApiException e) {
                  return e.status;
                }
              });
      var reject =
          pool.submit(
              () -> {
                gate.await();
                try {
                  content.transition(owner, document, 1, "reject", "需修订");
                  return 200;
                } catch (ApiException e) {
                  return e.status;
                }
              });
      gate.countDown();
      assertEquals(
          List.of(200, 409),
          java.util.stream.Stream.of(
                  approve.get(10, TimeUnit.SECONDS), reject.get(10, TimeUnit.SECONDS))
              .sorted()
              .toList());
      assertEquals(2, workflow.history(author, document, 0, Long.MAX_VALUE).items().size());
      assertEquals(
          "PUBLISHED".equals(content.read(author, document).status()) ? 1 : 0,
          content.search(reader, "待审核正文").size());
    }
  }

  @Test
  void decisionWaitingBehindTransferReadsTheLatestAssignment() throws Exception {
    assign(id(reviewer));
    var waiting = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              if (Thread.currentThread().getName().equals("stale-review")) waiting.countDown();
              return invocation.callRealMethod();
            })
        .when(repository)
        .lock(library);
    try (var pool = Executors.newSingleThreadExecutor(r -> new Thread(r, "stale-review"))) {
      Future<Integer> decision =
          new org.springframework.transaction.support.TransactionTemplate(transactions)
              .execute(
                  status -> {
                    repository.lock(library);
                    var future =
                        pool.submit(
                            () -> {
                              try {
                                content.transition(reviewer, document, 1, "approve");
                                return 200;
                              } catch (ApiException e) {
                                return e.status;
                              }
                            });
                    try {
                      assertTrue(waiting.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                      throw new RuntimeException(e);
                    }
                    assign(id(owner));
                    return future;
                  });
      assertEquals(403, decision.get(10, TimeUnit.SECONDS));
      assertEquals("PENDING", content.read(author, document).status());
    }
  }

  @Test
  void workflowReadAndTransferEndpointsRequireParticipantSessionAndCsrf() throws Exception {
    String route = "/api/documents/" + document + "/review-workflow";
    mvc.perform(get(route)).andExpect(status().isUnauthorized());
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(
            post(route + "/transfer")
                .with(user(owner))
                .session(session)
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(route + "/transfer")
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isBadRequest());
    assertEquals(400, rejected(() -> workflow.history(author, document, 0, 0)));
    assertEquals(400, rejected(() -> workflow.reviewers(author, document, 0, "x".repeat(81))));
    content.transition(reviewer, document, 1, "approve");
    assertEquals(403, rejected(() -> workflow.history(reader, document, 0, Long.MAX_VALUE)));
    assertEquals(404, rejected(() -> workflow.state(outsider, document, 0)));
  }

  @Test
  void decisionWaitingBehindPermissionRevocationCannotUseOldMembershipSnapshot() throws Exception {
    assign(id(reviewer));
    var waiting = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              if (Thread.currentThread().getName().equals("revoked-review")) waiting.countDown();
              return invocation.callRealMethod();
            })
        .when(repository)
        .lock(library);
    try (var pool = Executors.newSingleThreadExecutor(r -> new Thread(r, "revoked-review"))) {
      Future<Integer> decision =
          new org.springframework.transaction.support.TransactionTemplate(transactions)
              .execute(
                  status -> {
                    repository.lock(library);
                    var future =
                        pool.submit(
                            () -> {
                              try {
                                content.transition(reviewer, document, 1, "approve");
                                return 200;
                              } catch (ApiException e) {
                                return e.status;
                              }
                            });
                    try {
                      assertTrue(waiting.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                      throw new RuntimeException(e);
                    }
                    content.revoke(owner, library, id(reviewer));
                    return future;
                  });
      assertEquals(404, decision.get(10, TimeUnit.SECONDS));
      assertEquals("PENDING", content.read(author, document).status());
    }
  }

  long version() {
    return content.read(author, document).version();
  }

  ReviewReminderService.Receipt send() {
    return reminders.remind(author, document, 0, version());
  }

  List<WorkspaceSignals.Notice> notices(String actor) {
    return signals.get(actor).items().stream()
        .filter(n -> n.kind().equals("REVIEW_REMINDER"))
        .toList();
  }

  long count() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM document_review_reminder WHERE document_id=?", Long.class, document);
  }

  long auditCount() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='REVIEW_REMINDER_SENT'",
        Long.class,
        author);
  }

  @Test
  void firstReminderIsPrivateDoesNotApproveAndKeepsVersion() {
    long version = version();
    var info = reminders.info(author, document, 0);
    assertEquals(2, info.recipients());
    assertTrue(info.canRemind());
    var receipt = send();
    assertTrue(receipt.sent());
    assertEquals(start.plusSeconds(86400), receipt.nextAllowedAt());
    assertEquals(version, version());
    assertEquals("PENDING", content.read(author, document).status());
    assertEquals(1, notices(reviewer).size());
    assertEquals(1, notices(owner).size());
    assertTrue(notices(author).isEmpty());
    assertTrue(notices(reader).isEmpty());
    assertTrue(notices(outsider).isEmpty());
    assertEquals(1, auditCount());
    assertTrue(content.search(reader, "待审核正文").isEmpty());
  }

  @Test
  void cooldownDuplicateAndExactDayBoundaryProduceOneNewNotice() {
    send();
    var first = notices(reviewer).getFirst();
    signals.markRead(reviewer, first.key());
    assertTrue(notices(reviewer).getFirst().read());
    doReturn(start.plusSeconds(86399)).when(clock).instant();
    assertFalse(send().sent());
    assertEquals(1, auditCount());
    assertFalse(reminders.info(author, document, 0).canRemind());
    doReturn(start.plusSeconds(86400)).when(clock).instant();
    assertTrue(send().sent());
    assertEquals(2, auditCount());
    assertEquals(1, count());
    assertNotEquals(first.key(), notices(reviewer).getFirst().key());
    assertFalse(notices(reviewer).getFirst().read());
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> signals.markRead(reviewer, first.key())).status);
  }

  @Test
  void concurrentSendsHaveOnlyOneCommittedReminder() throws Exception {
    try (var pool = Executors.newFixedThreadPool(2)) {
      var gate = new CountDownLatch(1);
      Callable<Boolean> action =
          () -> {
            gate.await();
            return reminders.remind(author, document, 0, 1).sent();
          };
      var one = pool.submit(action);
      var two = pool.submit(action);
      gate.countDown();
      assertNotEquals(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS));
      assertEquals(1, count());
      assertEquals(1, auditCount());
    }
  }

  @Test
  void auditFailureRollsBackReminderAndNotification() {
    doThrow(new IllegalStateException("isolated audit failure"))
        .when(audit)
        .record(eq(author), eq("REVIEW_REMINDER_SENT"), anyString(), any());
    assertThrows(IllegalStateException.class, this::send);
    assertEquals(0, count());
    assertTrue(notices(reviewer).isEmpty());
  }

  @Test
  void selfReviewDisabledAccountsAndMissingReviewerAreExcluded() {
    jdbc.update(
        "UPDATE library_member SET member_role='REVIEWER' WHERE library_id=? AND user_id=?",
        library,
        id(author));
    jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username=?", owner);
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", reviewer);
    assertEquals(0, reminders.info(author, document, 0).recipients());
    assertFalse(reminders.info(author, document, 0).canRemind());
    assertEquals(409, assertThrows(ApiException.class, this::send).status);
    assertEquals(0, count());
  }

  @Test
  void readAndReviewPermissionsDoNotGrantReminderManagement() {
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> reminders.remind(reader, document, 0, 1)).status);
    assertEquals(
        403,
        assertThrows(ApiException.class, () -> reminders.remind(reviewer, document, 0, 1)).status);
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> reminders.remind(outsider, document, 0, 1)).status);
    assertEquals(0, count());
  }

  @Test
  void libraryManagerCanRemindWithoutGettingReviewPermission() {
    jdbc.update(
        "UPDATE library_member SET can_manage=TRUE,can_edit=FALSE,can_review=FALSE WHERE"
            + " library_id=? AND user_id=?",
        library,
        id(reader));
    assertTrue(reminders.remind(reader, document, 0, 1).sent());
    assertTrue(notices(reader).isEmpty());
    assertEquals(1, notices(reviewer).size());
  }

  @Test
  void documentAclAndRevocationHideReminderAndReadAcknowledgement() {
    governance.access(owner, document, true, List.of(id(author), id(reviewer)), version());
    assertEquals(1, reminders.info(author, document, 0).recipients());
    send();
    var notice = notices(reviewer).getFirst();
    assertTrue(notices(owner).isEmpty());
    content.revoke(owner, library, id(reviewer));
    assertTrue(notices(reviewer).isEmpty());
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> signals.markRead(reviewer, notice.key())).status);
    assertEquals(0, reminders.info(author, document, 0).recipients());
  }

  @Test
  void authorLosingMembershipCannotReuseCooldownResponse() {
    send();
    content.revoke(owner, library, id(author));
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> reminders.remind(author, document, 0, 1)).status);
  }

  @Test
  void terminalDecisionAndResubmissionInvalidateOldReminder() {
    send();
    var old = notices(reviewer).getFirst();
    content.transition(reviewer, document, 1, "reject", "请修改");
    assertTrue(notices(reviewer).isEmpty());
    assertEquals(409, assertThrows(ApiException.class, this::send).status);
    content.transition(author, document, 2, "submit");
    assertTrue(notices(reviewer).isEmpty());
    assertFalse(send().sent());
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> reminders.remind(author, document, 0, 1)).status);
    assertEquals(
        404, assertThrows(ApiException.class, () -> signals.markRead(reviewer, old.key())).status);
  }

  @Test
  void archivedLibraryHidesPendingReminderAndRejectsNewWrites() {
    send();
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertTrue(notices(reviewer).isEmpty());
    assertEquals(409, assertThrows(ApiException.class, this::send).status);
  }

  @Test
  void revisionRemindersUseRevisionVersionAndLeavePublishedOriginal() {
    content.transition(reviewer, document, 1, "approve");
    long revision =
        revisions.create(
            author,
            document,
            version(),
            "修订.txt",
            "新的修订内容".getBytes(StandardCharsets.UTF_8),
            "修订说明");
    revisions.transition(author, document, revision, 0, "submit");
    assertTrue(reminders.remind(author, document, revision, 1).sent());
    assertEquals(revision, notices(reviewer).getFirst().revision());
    assertEquals("待审核正文", content.read(reader, document).content());
    revisions.transition(reviewer, document, revision, 1, "approve");
    assertTrue(notices(reviewer).isEmpty());
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> reminders.remind(author, document, revision, 2))
            .status);
  }

  @Test
  void endpointRequiresSessionCsrfExplicitVersionAndTargetValidation() throws Exception {
    String route = "/api/documents/" + document + "/review-reminder";
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(get(route)).andExpect(status().isUnauthorized());
    mvc.perform(
            post(route)
                .with(user(author))
                .session(session)
                .contentType("application/json")
                .content("{\"version\":1}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(route)
                .with(user(author))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post(route)
                .with(user(author))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content("{\"version\":1}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sent").value(true));
    assertEquals(
        400, assertThrows(ApiException.class, () -> reminders.info(author, document, -1)).status);
  }
}
