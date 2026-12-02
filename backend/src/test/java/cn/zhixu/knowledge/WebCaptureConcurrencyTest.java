package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.processing.*;
import java.net.InetAddress;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@SpringBootTest(
    properties = {
      "spring.config.import=",
      "knowledge.bootstrap.password=",
      "knowledge.web-capture.enabled=true",
      "knowledge.web-capture.allowed-hosts=capture.example,redirect.example"
    })
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Timeout(20)
class WebCaptureConcurrencyTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ContentRepository repository;
  @Autowired AccountService accounts;
  @Autowired AuditService audit;
  @Autowired Clock clock;
  @Autowired PlatformTransactionManager manager;
  @Autowired WebCapturePolicy policy;
  @Autowired GovernanceService governance;
  @Autowired DocumentPurgeService purges;
  @MockitoBean WebPageClient client;
  String actor;
  long library;
  static final String URL = "https://capture.example/article";

  @BeforeEach
  void prepare() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    actor = "capture_race_" + UUID.randomUUID().toString().substring(0, 8);
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " (?,'unused',?,'USER')",
        actor,
        actor);
    library = content.createLibrary(actor, "并发隔离采集库", "");
    when(client.resolve(anyString(), anyLong()))
        .thenReturn(new InetAddress[] {InetAddress.getByName("1.1.1.1")});
  }

  WebCaptureService service(AuditService events) {
    return new WebCaptureService(
        policy, client, repository, content, accounts, jdbc, events, clock, manager);
  }

  static WebPageClient.Response body() {
    return new WebPageClient.Response(200, null, "<title>并发采集</title><body>实际事务验证</body>");
  }

  long count() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM knowledge_document WHERE library_id=?", Long.class, library);
  }

  @Test
  void twoServiceInstancesShareOneDurableRequestAndPerformNetworkOutsideTransactions()
      throws Exception {
    String key = UUID.randomUUID().toString();
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(client.get(any(), any(), anyLong()))
        .thenAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              entered.countDown();
              assertTrue(release.await(8, TimeUnit.SECONDS));
              return body();
            });
    var left = service(audit);
    var right = service(audit);
    var workers = Executors.newSingleThreadExecutor();
    try {
      var first = workers.submit(() -> left.capture(actor, library, URL, key));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      assertEquals(
          "RUNNING",
          jdbc.queryForObject(
              "SELECT state FROM web_capture_request WHERE library_id=?", String.class, library));
      assertEquals(
          409,
          assertThrows(ApiException.class, () -> right.capture(actor, library, URL, key)).status);
      release.countDown();
      var result = first.get(8, TimeUnit.SECONDS);
      var replay = right.capture(actor, library, URL, key);
      assertTrue(replay.replayed());
      assertEquals(result.documentId(), replay.documentId());
      assertEquals(1, count());
      verify(client, times(1)).get(any(), any(), anyLong());
    } finally {
      release.countDown();
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void finalTransactionFailureRollsBackDocumentQuotaAndSuccessAuditButAllowsRetry()
      throws Exception {
    String key = UUID.randomUUID().toString();
    when(client.get(any(), any(), anyLong())).thenReturn(body());
    var failedAudit = mock(AuditService.class);
    doThrow(new IllegalStateException("fixture final transaction failure"))
        .when(failedAudit)
        .record(anyString(), eq("WEB_PAGE_CAPTURED"), anyString(), anyLong());
    assertThrows(
        IllegalStateException.class, () -> service(failedAudit).capture(actor, library, URL, key));
    assertEquals(0, count());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, library));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='DOCUMENT_IMPORTED'",
            Integer.class,
            actor));
    assertEquals(
        "FAILED",
        jdbc.queryForObject(
            "SELECT state FROM web_capture_request WHERE library_id=?", String.class, library));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM web_capture_result r JOIN knowledge_document d ON"
                + " d.id=r.document_id WHERE d.library_id=?",
            Integer.class,
            library));
    assertNotNull(service(audit).capture(actor, library, URL, key));
    assertEquals(1, count());
  }

  @Test
  void committedErasureKeepsOnlyTheRequestTombstoneForOfflineReplayChecks() throws Exception {
    when(client.get(any(), any(), anyLong())).thenReturn(body());
    String key = UUID.randomUUID().toString();
    var captured = service(audit).capture(actor, library, URL, key);
    var document = content.read(actor, captured.documentId());
    governance.deleteDocument(actor, document.id(), document.version());
    jdbc.update(
        "UPDATE knowledge_document SET deleted_at=? WHERE id=?",
        java.sql.Timestamp.from(
            java.time.Instant.now().minus(31, java.time.temporal.ChronoUnit.DAYS)),
        document.id());
    var plan = purges.preview(actor, document.id());
    assertTrue(plan.eligible(), plan.blockers().toString());
    purges.purge(
        actor,
        document.id(),
        new DocumentPurgeService.Commit(
            plan.documentVersion(),
            plan.holdVersion(),
            plan.fingerprint(),
            UUID.randomUUID().toString(),
            plan.title(),
            "隔离采集恢复演练"));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM web_capture_result WHERE document_id=?",
            Integer.class,
            document.id()));
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> service(audit).capture(actor, library, URL, key))
            .status);
    assertEquals(
        "SUCCEEDED",
        jdbc.queryForObject(
            "SELECT state FROM web_capture_request WHERE library_id=?", String.class, library));
  }

  @Test
  void reclaimedLeaseFencesTheActuallyConcurrentOldWorker() throws Exception {
    String key = UUID.randomUUID().toString();
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var calls = new AtomicInteger();
    when(client.get(any(), any(), anyLong()))
        .thenAnswer(
            call -> {
              if (calls.getAndIncrement() == 0) {
                entered.countDown();
                assertTrue(release.await(8, TimeUnit.SECONDS));
              }
              return body();
            });
    var workers = Executors.newSingleThreadExecutor();
    try {
      var old = workers.submit(() -> service(audit).capture(actor, library, URL, key));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      jdbc.update(
          "UPDATE web_capture_request SET lease_until=? WHERE library_id=?",
          java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(5)),
          library);
      var winner = service(audit).capture(actor, library, URL, key);
      release.countDown();
      var failure = assertThrows(ExecutionException.class, () -> old.get(8, TimeUnit.SECONDS));
      assertEquals(409, ((ApiException) failure.getCause()).status);
      assertEquals(
          winner.documentId(), service(audit).capture(actor, library, URL, key).documentId());
      assertEquals(1, count());
      assertEquals(
          "SUCCEEDED",
          jdbc.queryForObject(
              "SELECT state FROM web_capture_request WHERE library_id=?", String.class, library));
      verify(client, times(2)).get(any(), any(), anyLong());
    } finally {
      release.countDown();
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
    }
  }
}
