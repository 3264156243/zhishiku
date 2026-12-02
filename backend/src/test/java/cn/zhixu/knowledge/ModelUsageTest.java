package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.conversation.*;
import cn.zhixu.knowledge.model.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ModelUsageTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ConversationService conversations;
  @Autowired ModelCallLedger ledger;
  @Autowired ModelUsageService usage;
  @Autowired MeteredAnswerService metered;
  @Autowired MockMvc mvc;
  @Autowired com.fasterxml.jackson.databind.ObjectMapper mapper;
  @MockitoSpyBean AuditService audit;
  @MockitoSpyBean AnswerModel model;
  @MockitoSpyBean Clock clock;
  String owner, reviewer, admin;
  long userId, library;

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      String url = c.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "usage_owner_" + suffix;
    reviewer = "usage_review_" + suffix;
    admin = "usage_admin_" + suffix;
    for (String name : List.of(owner, reviewer, admin))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          name,
          name,
          name.equals(admin) ? "ADMIN" : "USER");
    userId = uid(owner);
    library = content.createLibrary(owner, "用量机密库", "");
    content.member(owner, library, uid(reviewer), "REVIEWER");
    long document =
        content.upload(owner, library, "差旅机密.txt", "差旅机密正文".getBytes(StandardCharsets.UTF_8));
    content.transition(owner, document, 0, "submit");
    content.transition(reviewer, document, 1, "approve");
  }

  long uid(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  long conversation() {
    return conversations.create(owner, library, "私有会话").id();
  }

  String key() {
    return UUID.randomUUID().toString();
  }

  int failure(Runnable action) {
    return assertThrows(ApiException.class, action::run).status;
  }

  ModelUsageService.Filter filter() {
    return new ModelUsageService.Filter(
        Instant.now().minusSeconds(86400).truncatedTo(java.time.temporal.ChronoUnit.MICROS),
        Instant.now().plusSeconds(86400).truncatedTo(java.time.temporal.ChronoUnit.MICROS),
        userId,
        null,
        null,
        null,
        null);
  }

  ModelUsageService.Page page() {
    return usage.list(admin, filter(), null, 50);
  }

  String begin(boolean simulated, Long reserved) {
    return begin(key(), simulated, reserved);
  }

  String begin(String requestKey, boolean simulated, Long reserved) {
    return ledger.begin(
        owner, userId, library, 123, requestKey, "fixture-provider", simulated, 1L, 2L, reserved);
  }

  void policy(Long monthly, Integer concurrent) {
    var current = usage.getQuota(admin, userId);
    usage.saveQuota(admin, userId, current.version(), monthly, concurrent);
  }

  AnswerModel.Request request() {
    return new AnswerModel.Request(
        "system",
        "business",
        "question",
        List.of(),
        "BUILTIN",
        0,
        java.math.BigDecimal.ZERO,
        16000,
        null);
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM model_call WHERE library_id=?", library);
    jdbc.update("DELETE FROM model_account_quota WHERE user_id=?", userId);
    jdbc.update("DELETE FROM knowledge_conversation WHERE library_id=?", library);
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
          library);
    jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", library);
    jdbc.update("DELETE FROM library_member WHERE library_id=?", library);
    jdbc.update("DELETE FROM knowledge_library WHERE id=?", library);
    for (String name : List.of(owner, reviewer, admin)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", name);
      jdbc.update("DELETE FROM app_user WHERE username=?", name);
    }
  }

  @Test
  void mockUsesNormalEntryPointAndReportsUnknownTokens() throws Exception {
    long id = conversation();
    conversations.send(owner, id, 0, key(), "差旅");
    var p = page();
    assertEquals(1, p.summary().calls());
    assertEquals(1, p.summary().simulatedCalls());
    assertEquals(0, p.summary().reportedCalls());
    assertNull(p.summary().inputTokens());
    assertNull(p.items().getFirst().inputTokens());
    assertEquals("SUCCEEDED", p.items().getFirst().state());
    String json = mapper.writeValueAsString(p);
    for (String secret :
        List.of("机密", "私有会话", "systemPrompt", "businessPrompt", "conversationId", "requestKey"))
      assertFalse(json.contains(secret));
  }

  @Test
  void successfulRequestRetryIsCountedOnce() {
    long id = conversation();
    String key = key();
    conversations.send(owner, id, 0, key, "差旅");
    conversations.send(owner, id, 0, key.toUpperCase(Locale.ROOT), "差旅");
    assertEquals(1, page().summary().calls());
    verify(model, times(1)).complete(any());
  }

  @Test
  void noEvidenceAndUnauthorizedRequestsNeverCallModel() {
    long id = conversation();
    conversations.send(owner, id, 0, key(), "无匹配航海");
    assertEquals(404, failure(() -> conversations.send(admin, id, 1, key(), "差旅")));
    assertEquals(0, page().summary().calls());
    verify(model, never()).complete(any());
  }

  @Test
  void businessRollbackPreservesCallAndBlocksRepeatInvocation() {
    long id = conversation();
    String key = key();
    doThrow(new IllegalStateException("audit failure"))
        .when(audit)
        .record(owner, "CONVERSATION_TURN_CREATED", "CONVERSATION", id);
    assertThrows(IllegalStateException.class, () -> conversations.send(owner, id, 0, key, "差旅"));
    assertTrue(conversations.detail(owner, id).turns().isEmpty());
    assertEquals("SUCCEEDED", page().items().getFirst().state());
    assertEquals(409, failure(() -> conversations.send(owner, id, 0, key, "差旅")));
    verify(model, times(1)).complete(any());
  }

  @Test
  void modelFailurePersistsWithoutLeakingExceptionText() throws Exception {
    long id = conversation();
    String key = key();
    doThrow(new IllegalStateException("provider secret payload")).when(model).complete(any());
    assertEquals(502, failure(() -> conversations.send(owner, id, 0, key, "差旅")));
    assertEquals("FAILED", page().items().getFirst().state());
    assertFalse(mapper.writeValueAsString(page()).contains("secret"));
    assertEquals(409, failure(() -> conversations.send(owner, id, 0, key, "差旅")));
    assertEquals(0, ledger.getQuota(userId).inFlight());
  }

  @Test
  void actualSuccessAndFailureReceiptsAreSummedSeparatelyFromMocks() {
    doReturn(false).when(model).simulated();
    doReturn(new AnswerModel.Result("fixture answer", new AnswerModel.Usage(80, 20, "receipt-one")))
        .when(model)
        .complete(any());
    metered.answer(owner, userId, library, 123, key(), request());
    doThrow(new AnswerModel.Failure(new AnswerModel.Usage(7, 3, "receipt-two")))
        .when(model)
        .complete(any());
    assertEquals(502, failure(() -> metered.answer(owner, userId, library, 123, key(), request())));
    var summary = page().summary();
    assertEquals("87", summary.inputTokens());
    assertEquals("23", summary.outputTokens());
    assertEquals(2, summary.reportedCalls());
    assertEquals(1, summary.failed());
    assertEquals(0, summary.unreportedProviderCalls());
  }

  @Test
  void concurrentReservationsCannotExceedMonthlyLimit() throws Exception {
    policy(10000L, null);
    String existing = begin(false, 9900L);
    ledger.finish(owner, existing, "SUCCEEDED", new AnswerModel.Usage(9800, 100, "existing"));
    var gate = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Callable<Integer> action =
          () -> {
            gate.await();
            try {
              begin(false, 100L);
              return 200;
            } catch (ApiException error) {
              return error.status;
            }
          };
      var a = pool.submit(action);
      var b = pool.submit(action);
      gate.countDown();
      assertEquals(
          List.of(200, 429),
          java.util.stream.Stream.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS))
              .sorted()
              .toList());
    }
    assertEquals("10000", ledger.getQuota(userId).accountedTokens());
  }

  @Test
  void actualReceiptReleasesUnusedReservationAndLateReceiptIsIdempotent() {
    policy(100L, 1);
    String id = begin(false, 100L);
    assertEquals(429, failure(() -> begin(false, 1L)));
    ledger.finish(owner, id, "FAILED", null);
    assertEquals(0, ledger.getQuota(userId).inFlight());
    assertEquals("100", ledger.getQuota(userId).accountedTokens());
    assertEquals(429, failure(() -> begin(false, 1L)));
    var receipt = new AnswerModel.Usage(10, 10, "late-receipt");
    ledger.finish(owner, id, "FAILED", receipt);
    ledger.finish(owner, id, "FAILED", receipt);
    assertEquals("20", ledger.getQuota(userId).accountedTokens());
    assertEquals(
        409,
        failure(
            () ->
                ledger.finish(owner, id, "FAILED", new AnswerModel.Usage(11, 10, "late-receipt"))));
    begin(false, 80L);
    assertEquals("100", ledger.getQuota(userId).accountedTokens());
  }

  @Test
  void missingHardBoundPreventsProviderInvocationWhenQuotaEnabled() {
    policy(100L, null);
    doReturn(false).when(model).simulated();
    assertEquals(409, failure(() -> metered.answer(owner, userId, library, 123, key(), request())));
    verify(model, never()).complete(any());
    assertEquals(0, page().summary().calls());
  }

  @Test
  void unknownUnboundedCallsBlockNewCallsAfterQuotaEnabled() {
    String id = begin(false, null);
    ledger.finish(owner, id, "FAILED", null);
    policy(100L, null);
    assertEquals(1, ledger.getQuota(userId).unknownCalls());
    assertEquals(429, failure(() -> begin(false, 1L)));
    ledger.finish(owner, id, "FAILED", new AnswerModel.Usage(0, 0, "zero-receipt"));
    begin(false, 100L);
  }

  @Test
  void naturalMonthChangesInShanghaiAndOldPendingStillConsumesConcurrency() {
    policy(100L, 1);
    doReturn(Instant.parse("2026-11-30T15:59:59Z")).when(clock).instant();
    String id = begin(false, 100L);
    assertEquals("2026-11", ledger.getQuota(userId).month());
    doReturn(Instant.parse("2026-11-30T16:00:00Z")).when(clock).instant();
    assertEquals("2026-12", ledger.getQuota(userId).month());
    assertEquals("0", ledger.getQuota(userId).accountedTokens());
    assertEquals(429, failure(() -> begin(false, 1L)));
    ledger.finish(owner, id, "SUCCEEDED", new AnswerModel.Usage(60, 20, "old-month"));
    assertEquals("0", ledger.getQuota(userId).accountedTokens());
    begin(false, 100L);
  }

  @Test
  void simulatedCallsDoNotReserveTokensButObserveConcurrency() {
    policy(1L, 1);
    String id = begin(true, null);
    assertEquals("0", ledger.getQuota(userId).accountedTokens());
    assertEquals(429, failure(() -> begin(true, null)));
    assertThrows(
        IllegalArgumentException.class,
        () -> ledger.finish(owner, id, "SUCCEEDED", new AnswerModel.Usage(0, 0, "invalid-mock")));
    ledger.finish(owner, id, "SUCCEEDED", null);
    begin(true, null);
  }

  @Test
  void sameProviderReceiptCannotBeCountedForTwoRequests() {
    String a = begin(false, 100L), b = begin(false, 100L);
    var receipt = new AnswerModel.Usage(10, 10, "one-provider-event");
    ledger.finish(owner, a, "SUCCEEDED", receipt);
    assertEquals(409, failure(() -> ledger.finish(owner, b, "SUCCEEDED", receipt)));
    assertEquals("120", ledger.getQuota(userId).accountedTokens());
    assertEquals(1, page().summary().reportedCalls());
    String c = begin(false, 100L);
    ledger.finish(owner, c, "SUCCEEDED", new AnswerModel.Usage(10, 10, "ONE-PROVIDER-EVENT"));
    assertEquals(2, page().summary().reportedCalls());
  }

  @Test
  void providerOverrunIsRecordedTruthfullyAndBlocksFurtherRequests() {
    policy(100L, null);
    String id = begin(false, 100L);
    ledger.finish(owner, id, "SUCCEEDED", new AnswerModel.Usage(90, 11, "adapter-overrun"));
    assertEquals("101", ledger.getQuota(userId).accountedTokens());
    assertEquals(429, failure(() -> begin(false, 1L)));
  }

  @Test
  void ledgerAndQuotaAuditFailuresAreAtomic() {
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .recordOn(any(), eq(owner), eq("MODEL_CALL_STARTED"), eq("MODEL_CALL"), any());
    assertThrows(IllegalStateException.class, () -> begin(false, 10L));
    assertEquals(0, page().summary().calls());
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .recordOn(any(), eq(admin), eq("MODEL_QUOTA_UPDATED"), eq("USER"), eq(userId));
    assertThrows(IllegalStateException.class, () -> policy(100L, 1));
    assertNull(usage.getQuota(admin, userId).monthlyTokens());
    assertEquals(0, usage.getQuota(admin, userId).version());
  }

  @Test
  void failedSettlementLeavesPendingAndCannotReinvoke() {
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .recordOn(any(), eq(owner), eq("MODEL_CALL_SUCCEEDED"), eq("MODEL_CALL"), any());
    long id = conversation();
    String key = key();
    assertThrows(IllegalStateException.class, () -> conversations.send(owner, id, 0, key, "差旅"));
    assertEquals("PENDING", page().items().getFirst().state());
    assertEquals(409, failure(() -> conversations.send(owner, id, 0, key, "差旅")));
    verify(model, times(1)).complete(any());
  }

  @Test
  void fullBusinessPoolCannotStarveIndependentLedger() throws Exception {
    var gate = new CountDownLatch(5);
    var tx = new TransactionTemplate(new JdbcTransactionManager(jdbc.getDataSource()));
    try (var pool = Executors.newFixedThreadPool(5)) {
      List<Future<String>> tasks = new ArrayList<>();
      for (int i = 0; i < 5; i++)
        tasks.add(
            pool.submit(
                () ->
                    tx.execute(
                        status -> {
                          jdbc.queryForObject("SELECT COUNT(*) FROM app_user", Long.class);
                          gate.countDown();
                          try {
                            if (!gate.await(10, TimeUnit.SECONDS))
                              throw new IllegalStateException("pool barrier");
                          } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                          }
                          return begin(true, null);
                        })));
      Set<String> ids = new HashSet<>();
      for (var task : tasks) ids.add(task.get(20, TimeUnit.SECONDS));
      assertEquals(5, ids.size());
    }
  }

  @Test
  void adminPermissionCsrfAndStrictQuotaTypesAreEnforced() throws Exception {
    String base = "/api/admin/model-usage/accounts/" + userId + "/quota";
    mvc.perform(get(base).sessionAttr("accountVersion", 0L).with(user(owner)))
        .andExpect(status().isForbidden());
    mvc.perform(
            put(base)
                .sessionAttr("accountVersion", 0L)
                .with(user(admin))
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden());
    for (String body :
        List.of(
            "{\"version\":0,\"monthlyTokens\":\"100\",\"maxConcurrent\":1}",
            "{\"version\":0,\"monthlyTokens\":0,\"maxConcurrent\":1}",
            "{\"version\":0,\"monthlyTokens\":100,\"maxConcurrent\":1.1}",
            "{\"version\":0,\"monthlyTokens\":100,\"maxConcurrent\":1,\"extra\":true}",
            "{\"version\":0}"))
      mvc.perform(
              put(base)
                  .sessionAttr("accountVersion", 0L)
                  .with(user(admin))
                  .with(csrf())
                  .contentType("application/json")
                  .content(body))
          .andExpect(status().isBadRequest());
    mvc.perform(
            put(base)
                .sessionAttr("accountVersion", 0L)
                .with(user(admin))
                .with(csrf())
                .contentType("application/json")
                .content("{\"version\":0,\"monthlyTokens\":100,\"maxConcurrent\":1}"))
        .andExpect(status().isOk());
    assertEquals(409, failure(() -> usage.saveQuota(admin, userId, 0, 200L, 2)));
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", admin);
    assertEquals(403, failure(() -> page()));
    jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username=?", admin);
    assertEquals(401, failure(() -> page()));
  }

  @Test
  void paginationFilteringAndDateBoundariesPreserveWholeScopeTotals() {
    for (int i = 0; i < 4; i++) begin(true, null);
    var first = usage.list(admin, filter(), null, 2);
    var second = usage.list(admin, filter(), first.nextBefore(), 2);
    assertEquals(4, first.summary().calls());
    assertEquals(4, second.summary().calls());
    assertNull(second.nextBefore());
    assertTrue(first.items().getLast().id() > second.items().getFirst().id());
    var f = filter();
    assertEquals(
        0,
        usage
            .list(
                admin,
                new ModelUsageService.Filter(
                    f.from(), f.until(), userId, library + 1, "ANSWER", null, null),
                null,
                20)
            .summary()
            .calls());
    assertEquals(
        400,
        failure(
            () ->
                usage.list(
                    admin,
                    new ModelUsageService.Filter(
                        f.from(), f.until(), userId, null, "' OR 1=1", null, null),
                    null,
                    20)));
    assertEquals(
        400,
        failure(
            () ->
                usage.list(
                    admin,
                    new ModelUsageService.Filter(f.until(), f.from(), null, null, null, null, null),
                    null,
                    20)));
    assertEquals(400, failure(() -> usage.list(admin, f, -1L, 20)));
    assertEquals(400, failure(() -> usage.list(admin, f, null, 51)));
    jdbc.update(
        "UPDATE model_call SET created_at=? WHERE library_id=?",
        java.sql.Timestamp.from(f.from()),
        library);
    var sameRange =
        new ModelUsageService.Filter(f.from(), f.until(), userId, null, null, null, null);
    assertEquals(4, usage.list(admin, sameRange, null, 20).summary().calls());
    jdbc.update(
        "UPDATE model_call SET created_at=? WHERE library_id=?",
        java.sql.Timestamp.from(f.until()),
        library);
    assertEquals(0, usage.list(admin, sameRange, null, 20).summary().calls());
  }

  @Test
  void invalidModelAnswerStillRetainsActualReceiptAndStableInvocationId() {
    doReturn(false).when(model).simulated();
    doReturn(new AnswerModel.Result("", new AnswerModel.Usage(5, 2, "invalid-answer-receipt")))
        .when(model)
        .complete(any());
    assertEquals(502, failure(() -> metered.answer(owner, userId, library, 123, key(), request())));
    var entry = page().items().getFirst();
    assertEquals("FAILED", entry.state());
    assertEquals("5", entry.inputTokens());
    verify(model).complete(eq(entry.requestId()), any());
  }

  @Test
  void concurrencyAdmissionStopsNormalEntryBeforeInvocation() {
    policy(1L, 1);
    String active = begin(true, null);
    long id = conversation();
    assertEquals(429, failure(() -> conversations.send(owner, id, 0, key(), "差旅")));
    verify(model, never()).complete(any());
    ledger.finish(owner, active, "SUCCEEDED", null);
    conversations.send(owner, id, 0, key(), "差旅");
    verify(model, times(1)).complete(any());
  }

  @Test
  void deletingConversationRetainsMinimalLedgerAndUsage() {
    long id = conversation();
    conversations.send(owner, id, 0, key(), "差旅");
    conversations.delete(owner, id);
    assertEquals(1, page().summary().calls());
    assertEquals(404, failure(() -> conversations.detail(owner, id)));
  }
}
