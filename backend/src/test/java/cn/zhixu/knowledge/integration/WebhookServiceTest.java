package cn.zhixu.knowledge.integration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.processing.ParserClient;
import cn.zhixu.knowledge.processing.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
class WebhookServiceTest {
  @Autowired WebhookService service;
  @Autowired ContentService content;
  @Autowired TaskService tasks;
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper mapper;
  @MockitoSpyBean WebhookTransport transport;
  @MockitoSpyBean AuditService audit;
  @MockitoSpyBean Clock clock;

  private String owner, reviewer, otherAdmin;
  private long library, source, ownerId, reviewerId;
  private Instant now;

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      String url = c.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    doReturn(now).when(clock).instant();
    doReturn(true).when(transport).configured();
    doReturn("a".repeat(64)).when(transport).fingerprint();
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "hook_owner_" + suffix;
    reviewer = "hook_reader_" + suffix;
    otherAdmin = "hook_admin_" + suffix;
    ownerId = userId(owner, "ADMIN");
    reviewerId = userId(reviewer, "USER");
    userId(otherAdmin, "ADMIN");
    library = content.createLibrary(owner, "回调测试库", "");
    source = content.createLibrary(owner, "来源资料库", "");
    content.member(owner, library, reviewerId, "REVIEWER");
  }

  @AfterEach
  void cleanup() {
    for (String table :
        List.of(
            "document_provenance_source",
            "document_provenance_library",
            "document_task",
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
              + " WHERE document_id IN"
              + " (SELECT id FROM knowledge_document WHERE library_id=?)",
          library);
    jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", library);
    jdbc.update("DELETE FROM library_member WHERE library_id IN (?,?)", library, source);
    jdbc.update("DELETE FROM knowledge_library WHERE id IN (?,?)", library, source);
    jdbc.update("DELETE FROM app_user WHERE username IN (?,?,?)", owner, reviewer, otherAdmin);
  }

  private long userId(String username, String role) {
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role)"
            + " VALUES (?,'unused',?,?)",
        username,
        username,
        role);
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, username);
  }

  private long draft(String title) {
    return content.upload(owner, library, title + ".txt", title.getBytes(StandardCharsets.UTF_8));
  }

  private long review(String title, String action) {
    long id = draft(title);
    content.transition(owner, id, 0, "submit");
    content.transition(reviewer, id, 1, action);
    return id;
  }

  private void enable() {
    assertTrue(service.configure(owner, library, true, 0).active());
  }

  private WebhookService.Delivery last() {
    return service.recent(owner, library).getFirst();
  }

  private void advance(long seconds) {
    now = now.plusSeconds(seconds);
    doReturn(now).when(clock).instant();
  }

  private int failure(Runnable call) {
    return assertThrows(ApiException.class, call::run).status;
  }

  @Test
  void endpointRequiresAdministratorAndOwnerAndAcceptsNoAddress() throws Exception {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    String endpoint = "/api/admin/webhooks/" + library;
    for (String actor : List.of(reviewer, otherAdmin))
      mvc.perform(get(endpoint).with(user(actor)).session(session))
          .andExpect(status().is4xxClientError());
    mvc.perform(
            put(endpoint)
                .with(user(owner))
                .session(session)
                .contentType("application/json")
                .content("{\"enabled\":true,\"version\":0}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            put(endpoint)
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content(
                    "{\"enabled\":true,\"version\":0,\"destination\":\"https://example.invalid\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            put(endpoint)
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content("{\"enabled\":true,\"version\":0}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.active").value(true))
        .andExpect(jsonPath("$.destination").doesNotExist());
    assertEquals(409, failure(() -> service.configure(owner, library, false, 0)));
  }

  @Test
  void reviewEventsAreCommittedExactlyWithReviewTransactions() {
    review("未启用时审核", "approve");
    assertTrue(service.recent(owner, library).isEmpty());
    enable();
    long id = draft("审核回滚");
    content.transition(owner, id, 0, "submit");
    doThrow(new org.springframework.dao.DataIntegrityViolationException("audit fault"))
        .when(audit)
        .record(eq(reviewer), eq("DOCUMENT_APPROVE"), eq("DOCUMENT"), eq(id));
    assertThrows(
        org.springframework.dao.DataAccessException.class,
        () -> content.transition(reviewer, id, 1, "approve"));
    assertEquals("PENDING", content.read(owner, id).status());
    assertTrue(service.recent(owner, library).isEmpty());
    review("审核通过事件", "approve");
    review("审核退回事件", "reject");
    assertEquals(
        List.of("DOCUMENT_REJECTED", "DOCUMENT_APPROVED"),
        service.recent(owner, library).stream().map(WebhookService.Delivery::type).toList());
  }

  @Test
  void restrictedAndDerivedDocumentsAreExcludedAndRechecked() {
    enable();
    long restricted = draft("受限资料");
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", restricted);
    jdbc.update(
        "INSERT INTO document_acl(document_id,user_id) VALUES (?,?),(?,?)",
        restricted,
        ownerId,
        restricted,
        reviewerId);
    long derived = draft("派生资料");
    jdbc.update("INSERT INTO document_provenance_library VALUES (?,?)", derived, source);
    content.member(owner, source, reviewerId, "READER");
    for (long id : List.of(restricted, derived)) {
      content.transition(owner, id, 0, "submit");
      content.transition(reviewer, id, 1, "approve");
    }
    assertTrue(service.recent(owner, library).isEmpty());
    long queued = review("入队后收紧授权", "approve");
    var lease = service.claim();
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", queued);
    assertFalse(service.admit(lease));
    assertEquals("CANCELLED", last().state());
  }

  @Test
  void retryWaitAndSuccessKeepStablePayloadAndUseFiveSecondFirstBackoff() throws Exception {
    enable();
    review("投递失败后恢复", "approve");
    doReturn(500, 200).when(transport).post(anyLong(), any(byte[].class));
    var runner = new WebhookRunner(service, transport, mapper, clock);
    runner.process();
    var failed = last();
    assertEquals("RETRY_WAIT", failed.state());
    assertEquals(5L, failed.nextAttemptAt().getEpochSecond() - now.getEpochSecond());
    runner.process();
    assertEquals(1, last().totalAttempts());
    advance(5);
    runner.process();
    var attempts = ArgumentCaptor.forClass(byte[].class);
    verify(transport, times(2)).post(anyLong(), attempts.capture());
    assertArrayEquals(attempts.getAllValues().getFirst(), attempts.getAllValues().getLast());
    var body = mapper.readTree(attempts.getValue());
    assertEquals(
        Set.of("schemaVersion", "eventId", "type", "occurredAt", "libraryId"),
        body.properties().stream()
            .map(java.util.Map.Entry::getKey)
            .collect(java.util.stream.Collectors.toSet()));
    assertEquals(failed.eventId(), body.path("eventId").textValue());
    assertEquals("SUCCEEDED", last().state());
    assertEquals(2, last().totalAttempts());
  }

  @Test
  void fourAttemptsAndThreeManualRequeuesAreBounded() {
    enable();
    review("退避上限", "approve");
    var eventId = UUID.fromString(last().eventId());
    for (long delay : List.of(5L, 30L, 120L, 0L)) {
      service.complete(service.claim(), 500);
      advance(delay);
    }
    assertNull(service.claim());
    assertEquals("FAILED", last().state());
    for (int i = 0; i < 3; i++) {
      service.retry(owner, library, eventId);
      service.complete(service.claim(), 302);
      assertEquals("FAILED", last().state());
      assertEquals(eventId.toString(), last().eventId());
    }
    assertEquals(7, last().totalAttempts());
    assertEquals(409, failure(() -> service.retry(owner, library, eventId)));
  }

  @Test
  void leaseIsExclusiveAndStaleWorkerCannotOverwriteResult() throws Exception {
    enable();
    review("并发领取", "approve");
    WebhookService.Lease first;
    try (var pool = Executors.newFixedThreadPool(2)) {
      var results =
          pool.invokeAll(List.<Callable<WebhookService.Lease>>of(service::claim, service::claim));
      var a = results.getFirst().get();
      var b = results.getLast().get();
      assertTrue((a == null) != (b == null));
      first = a != null ? a : b;
    }
    advance(31);
    var stolen = service.claim();
    assertNotEquals(first.token(), stolen.token());
    assertFalse(service.admit(first));
    service.complete(stolen, 200);
    service.complete(first, 500);
    assertEquals("SUCCEEDED", last().state());
  }

  @Test
  void disableAndAuthorizationChangesCancelScheduledDelivery() {
    enable();
    review("停用回调", "approve");
    assertFalse(service.configure(owner, library, false, 1).enabled());
    assertEquals("CANCELLED", last().state());
    assertNull(service.claim());
    service.configure(owner, library, true, 2);
    review("账号安全版本", "approve");
    jdbc.update("UPDATE app_user SET auth_version=auth_version+1 WHERE id=?", ownerId);
    assertFalse(service.subscription(owner, library).active());
    assertNull(service.claim());
    assertEquals("CANCELLED", last().state());
    service.configure(owner, library, true, 3);
    review("目标地址变更", "reject");
    doReturn("b".repeat(64)).when(transport).fingerprint();
    assertFalse(service.subscription(owner, library).active());
    assertNull(service.claim());
    assertEquals("CANCELLED", last().state());
    service.configure(owner, library, true, 4);
    assertNull(service.claim());
  }

  @Test
  void signatureMatchesKnownVectorAndRejectedTransportConfigurationFailsClosed() {
    byte[] secret = new byte[32];
    byte[] body = "{\"test\":1}".getBytes(StandardCharsets.UTF_8);
    assertEquals(
        "v1=a662b991b3fc913389983756fd94eea084d936880f4f740432ded6dc4124948f",
        WebhookTransport.signature(secret, 1760000000L, body));
    assertNotEquals(
        WebhookTransport.signature(secret, 1760000000L, body),
        WebhookTransport.signature(secret, 1760000000L, "{}".getBytes(StandardCharsets.UTF_8)));
    String key = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    for (String address :
        List.of(
            "http://localhost/x",
            "https://name@localhost/x",
            "https://localhost/x?k=s",
            "https://localhost/x#y",
            "https://localhost/x/../other"))
      assertThrows(IllegalArgumentException.class, () -> new WebhookTransport(true, address, key));
    assertThrows(
        IllegalArgumentException.class,
        () -> new WebhookTransport(true, "https://localhost/x", "short"));
  }

  @Test
  void processingSuccessAndTerminalFailureUseExistingParserTransitions() {
    enable();
    for (boolean success : List.of(true, false)) {
      long id = draft("异步解析" + success);
      String token = UUID.randomUUID().toString();
      jdbc.update("UPDATE knowledge_document SET parse_state='RUNNING' WHERE id=?", id);
      jdbc.update(
          """
          INSERT INTO document_task(document_id,actor_id,source_object_key,source_filename,format,
              state,attempts,lease_token,lease_until)
          VALUES (?,?,?,'fixture.pdf','pdf','RUNNING',1,?,CURRENT_TIMESTAMP(6))
          """,
          id,
          ownerId,
          "1".repeat(32),
          token);
      long taskId =
          jdbc.queryForObject("SELECT id FROM document_task WHERE document_id=?", Long.class, id);
      var lease =
          new TaskService.Lease(
              taskId, id, library, ownerId, "1".repeat(32), "pdf", token, 1, 4, 0);
      if (success) {
        tasks.succeed(
            lease,
            new ParserClient.Result(
                List.of(new ParserClient.Segment("第1页", "机密正文", 1, null, null, null)), List.of()));
      } else {
        tasks.fail(lease, new ParserClient.Failure("TEST_FAILURE", "终止解析", false));
      }
      assertEquals(success ? "DOCUMENT_PARSE_SUCCEEDED" : "DOCUMENT_PARSE_FAILED", last().type());
    }
  }
}
