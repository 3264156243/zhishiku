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
import cn.zhixu.knowledge.processing.*;
import java.net.InetAddress;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(
    properties = {
      "spring.config.import=",
      "knowledge.bootstrap.password=",
      "knowledge.web-capture.enabled=true",
      "knowledge.web-capture.allowed-hosts=capture.example,redirect.example"
    })
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Transactional
class WebCaptureTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ContentRepository repository;
  @Autowired AccountService accounts;
  @Autowired AuditService audit;
  @Autowired Clock clock;
  @Autowired PlatformTransactionManager manager;
  @Autowired WebCaptureService captures;
  @Autowired WebCapturePolicy policy;
  @Autowired MockMvc mvc;
  @MockitoBean WebPageClient client;
  long library;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    for (String name : List.of("capture_owner", "capture_editor", "capture_reader"))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,'USER')",
          name,
          name);
    library = content.createLibrary("capture_owner", "网页采集验收", "");
    content.member("capture_owner", library, id("capture_editor"), "EDITOR");
    content.member("capture_owner", library, id("capture_reader"), "READER");
    when(client.resolve(anyString(), anyLong()))
        .thenReturn(new InetAddress[] {InetAddress.getByName("1.1.1.1")});
    when(client.get(any(), any(), anyLong()))
        .thenReturn(
            new WebPageClient.Response(
                200,
                null,
                "<html><title>企业通知</title><body><h1>政策说明</h1><p>入职材料清单 &amp;"
                    + " 办理流程</p><script>alert('do not retain')</script><img"
                    + " src='http://127.0.0.1/trap'></body></html>"));
  }

  long id(String name) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
  }

  long documents() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM knowledge_document WHERE library_id=?", Long.class, library);
  }

  int failure(Runnable action) {
    return assertThrows(ApiException.class, action::run).status;
  }

  @Test
  void capturePersistsSnapshotSourceTimestampAndCompletedTask() throws Exception {
    var result = captures.capture("capture_editor", library, "https://capture.example/article");
    var document = content.read("capture_editor", result.documentId());
    assertEquals("DRAFT", document.status());
    assertEquals("企业通知.txt", document.filename());
    assertTrue(document.content().contains("入职材料清单 & 办理流程"));
    assertTrue(document.content().contains(result.capturedAt().toString()));
    assertTrue(document.content().contains("https://capture.example/article"));
    assertFalse(document.content().contains("alert("));
    assertFalse(document.content().contains("/trap"));
    assertEquals(
        "https://capture.example/article",
        jdbc.queryForObject(
            "SELECT source FROM document_metadata WHERE document_id=?",
            String.class,
            result.documentId()));
    assertEquals(
        "SUCCEEDED",
        jdbc.queryForObject(
            "SELECT state FROM document_task WHERE document_id=?",
            String.class,
            result.documentId()));
    assertEquals(404, failure(() -> content.read("capture_reader", result.documentId())));
    verify(client, times(1)).get(any(), any(), anyLong());
  }

  @Test
  void protectedDestinationsAndMixedDnsAreRejectedBeforeTransport() throws Exception {
    for (String url :
        List.of(
            "http://127.0.0.1/",
            "http://169.254.169.254/latest",
            "http://2130706433/",
            "http://[::1]/",
            "file:///etc/passwd",
            "https://capture.example:8443/",
            "https://capture.example@127.0.0.1/",
            "https://not-allowed.example/"))
      assertEquals(400, failure(() -> captures.capture("capture_editor", library, url)));
    verify(client, never()).resolve(anyString(), anyLong());
    when(client.resolve(anyString(), anyLong()))
        .thenReturn(
            new InetAddress[] {
              InetAddress.getByName("1.1.1.1"), InetAddress.getByName("10.0.0.1")
            });
    assertEquals(
        400,
        failure(() -> captures.capture("capture_editor", library, "https://capture.example/")));
    verify(client, never()).get(any(), any(), anyLong());
    assertEquals(0, documents());
  }

  @Test
  void redirectsRevalidateDestinationAndStopBeforePrivateNetwork() throws Exception {
    when(client.get(any(), any(), anyLong()))
        .thenReturn(new WebPageClient.Response(302, "https://redirect.example/private", ""));
    when(client.resolve(eq("redirect.example"), anyLong()))
        .thenReturn(new InetAddress[] {InetAddress.getByName("169.254.169.254")});
    assertEquals(
        400,
        failure(() -> captures.capture("capture_editor", library, "https://capture.example/")));
    verify(client, times(1)).get(any(), any(), anyLong());
    assertEquals(0, documents());
  }

  @Test
  void redirectLimitAndRelativeRedirectAreHandled() throws Exception {
    when(client.get(any(), any(), anyLong()))
        .thenReturn(new WebPageClient.Response(302, "/next", ""));
    assertEquals(
        422,
        failure(() -> captures.capture("capture_editor", library, "https://capture.example/")));
    verify(client, times(4)).get(any(), any(), anyLong());
    assertEquals(0, documents());
  }

  @Test
  void disabledCollectionPerformsNoDnsOrHttp() {
    var disabled =
        new WebCaptureService(
            new WebCapturePolicy(false, "capture.example"),
            client,
            repository,
            content,
            accounts,
            jdbc,
            audit,
            clock,
            manager);
    assertFalse(disabled.capability("capture_editor", library).enabled());
    assertEquals(
        409,
        failure(() -> disabled.capture("capture_editor", library, "https://capture.example/")));
    verifyNoInteractions(client);
  }

  @Test
  void currentWritePermissionAndQuotaAreRecheckedAfterFetch() throws Exception {
    when(client.get(any(), any(), anyLong()))
        .thenAnswer(
            invocation -> {
              content.revoke("capture_owner", library, id("capture_editor"));
              return new WebPageClient.Response(200, null, "<title>测试</title><body>撤权后的内容</body>");
            });
    assertEquals(
        404,
        failure(() -> captures.capture("capture_editor", library, "https://capture.example/")));
    assertEquals(0, documents());
  }

  @Test
  void quotaFailureAndEmptyContentCreateNoDocument() throws Exception {
    jdbc.update("UPDATE knowledge_library SET quota_bytes=1 WHERE id=?", library);
    assertEquals(
        409,
        failure(() -> captures.capture("capture_editor", library, "https://capture.example/")));
    assertEquals(0, documents());
    when(client.get(any(), any(), anyLong()))
        .thenReturn(
            new WebPageClient.Response(
                200,
                null,
                "<html><title>没有正文</title><body><script>ignored()</script></body></html>"));
    assertEquals(
        422,
        failure(() -> captures.capture("capture_editor", library, "https://capture.example/")));
    assertEquals(0, documents());
  }

  @Test
  void actualTlsCaptureCanBeIndependentlyApprovedReadAndSearched() throws Exception {
    try (var fixture = new cn.zhixu.knowledge.processing.TrustedWebFixture()) {
      when(client.get(any(), any(), anyLong()))
          .thenAnswer(call -> fixture.fetch(call.getArgument(0), call.getArgument(2)));
      var result = captures.capture("capture_editor", library, "https://capture.example/article");
      var document = content.read("capture_editor", result.documentId());
      assertEquals("弹簧厂采集资料", result.title());
      assertEquals("https://capture.example/article", result.source());
      assertEquals(result.source(), result.finalUrl());
      assertTrue(document.content().contains("弹簧生产线"));
      assertTrue(document.content().contains(result.capturedAt().toString()));
      assertEquals(404, failure(() -> content.read("capture_reader", document.id())));
      var session = new MockHttpSession();
      session.setAttribute("accountVersion", 0L);
      mvc.perform(
              get("/api/search/fulltext")
                  .param("q", "弹簧")
                  .param("libraryId", Long.toString(library))
                  .session(session)
                  .with(user("capture_reader")))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.total").value(0));
      content.transition("capture_editor", document.id(), document.version(), "submit");
      var pending = content.read("capture_owner", document.id());
      assertEquals("PENDING", pending.status());
      content.transition("capture_owner", document.id(), pending.version(), "approve");
      assertEquals("PUBLISHED", content.read("capture_reader", document.id()).status());
      mvc.perform(
              get("/api/search/fulltext")
                  .param("q", "弹簧")
                  .param("libraryId", Long.toString(library))
                  .session(session)
                  .with(user("capture_reader")))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.total").value(1));
      assertEquals(1, fixture.articles.get());
    }
  }

  @Test
  void actualTlsRedirectIsRejectedBeforeMetadataAddressCanBeResolved() throws Exception {
    try (var fixture = new cn.zhixu.knowledge.processing.TrustedWebFixture()) {
      when(client.get(any(), any(), anyLong()))
          .thenAnswer(call -> fixture.fetch(call.getArgument(0), call.getArgument(2)));
      assertEquals(
          400,
          failure(
              () ->
                  captures.capture("capture_editor", library, "https://capture.example/redirect")));
      verify(client, times(1)).resolve(eq("capture.example"), anyLong());
      verify(client, times(1)).get(any(), any(), anyLong());
      assertEquals(0, fixture.articles.get());
      assertEquals(0, documents());
    }
  }

  @Test
  void timedOutDnsCreatesNoContentAndDoesNotKeepTheCaptureSlot() throws Exception {
    when(client.resolve(anyString(), anyLong())).thenThrow(new ApiException(504, "网页域名解析超时"));
    for (int attempt = 0; attempt < 3; attempt++)
      assertEquals(
          504,
          failure(() -> captures.capture("capture_editor", library, "https://capture.example/")));
    verify(client, never()).get(any(), any(), anyLong());
    assertEquals(0, documents());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE action='WEB_PAGE_CAPTURED' AND"
                + " actor='capture_editor'",
            Integer.class));
    doReturn(new InetAddress[] {InetAddress.getByName("1.1.1.1")})
        .when(client)
        .resolve(anyString(), anyLong());
    assertNotNull(captures.capture("capture_editor", library, "https://capture.example/"));
    assertEquals(1, documents());
  }

  @Test
  void dnsLookupFailureAndHttpTimeoutSaveNoDocument() throws Exception {
    when(client.resolve(anyString(), anyLong())).thenThrow(new java.net.UnknownHostException());
    assertEquals(
        502,
        failure(() -> captures.capture("capture_editor", library, "https://capture.example/")));
    verify(client, never()).get(any(), any(), anyLong());
    doReturn(new InetAddress[] {InetAddress.getByName("1.1.1.1")})
        .when(client)
        .resolve(anyString(), anyLong());
    when(client.get(any(), any(), anyLong())).thenThrow(new ApiException(504, "网页采集超时"));
    assertEquals(
        504,
        failure(() -> captures.capture("capture_editor", library, "https://capture.example/")));
    assertEquals(0, documents());
  }

  @Test
  void dnsAndAllRedirectHopsShareOneOverallDeadline() throws Exception {
    var deadline = new java.util.concurrent.atomic.AtomicLong();
    when(client.resolve(anyString(), anyLong()))
        .thenAnswer(
            call -> {
              long supplied = call.getArgument(1);
              if (deadline.get() == 0) deadline.set(supplied);
              assertEquals(deadline.get(), supplied);
              assertTrue(supplied - System.nanoTime() > 0);
              assertTrue(
                  supplied - System.nanoTime()
                      <= java.util.concurrent.TimeUnit.SECONDS.toNanos(20));
              return new InetAddress[] {InetAddress.getByName("1.1.1.1")};
            });
    var hop = new java.util.concurrent.atomic.AtomicInteger();
    when(client.get(any(), any(), anyLong()))
        .thenAnswer(
            call -> {
              assertEquals(deadline.get(), (long) call.getArgument(2));
              return hop.getAndIncrement() == 0
                  ? new WebPageClient.Response(302, "https://redirect.example/article", "")
                  : new WebPageClient.Response(200, null, "<title>预算</title><body>重定向共用预算</body>");
            });
    var result = captures.capture("capture_editor", library, "https://capture.example/");
    assertEquals("https://redirect.example/article", result.finalUrl());
    assertEquals(2, hop.get());
    assertEquals(1, documents());
  }

  @Test
  void httpEndpointRequiresCsrfAndHidesCapabilityFromReader() throws Exception {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    String route = "/api/libraries/" + library + "/web-captures";
    mvc.perform(get(route + "/capability").session(session).with(user("capture_editor")))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.enabled").value(true));
    mvc.perform(get(route + "/capability").session(session).with(user("capture_reader")))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(route)
                .session(session)
                .with(user("capture_editor"))
                .contentType("application/json")
                .content("{\"url\":\"https://capture.example/\"}"))
        .andExpect(status().isForbidden());
    verifyNoInteractions(client);
    mvc.perform(
            post(route)
                .session(session)
                .with(user("capture_editor"))
                .with(csrf())
                .contentType("application/json")
                .content("{\"url\":\"https://capture.example/\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.title").value("企业通知"));
  }
}
