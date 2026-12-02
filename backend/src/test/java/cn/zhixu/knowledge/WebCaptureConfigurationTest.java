package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.processing.*;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;

class WebCaptureConfigurationTest extends WebCaptureTest {
  @Autowired WebCaptureConfigurationService configuration;
  static final String ADMIN = "capture_config_admin";

  @BeforeEach
  void administrator() {
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " (?,'unused',?,'ADMIN')",
        ADMIN,
        ADMIN);
  }

  @Test
  void defaultsPreserveDeploymentAndSaveNormalizesWithoutNetwork() {
    var initial = configuration.read(ADMIN);
    assertFalse(initial.configured());
    assertTrue(initial.deploymentEnabled());
    assertTrue(initial.enabled());
    assertEquals(List.of("capture.example", "redirect.example"), initial.allowedHosts());
    var saved =
        configuration.save(
            ADMIN, false, List.of(" Docs.Example.com ", "docs.example.com"), initial.version());
    assertEquals(List.of("docs.example.com"), saved.allowedHosts());
    assertFalse(saved.enabled());
    assertTrue(saved.configured());
    assertEquals(initial.version() + 1, saved.version());
    assertEquals(ADMIN, saved.updatedBy());
    assertNotNull(saved.updatedAt());
    assertEquals(saved, configuration.read(ADMIN));
    verifyNoInteractions(client);
    assertEquals(
        409,
        failure(() -> captures.capture("capture_editor", library, "https://docs.example.com/")));
    verifyNoInteractions(client);
  }

  @Test
  void onlyCurrentAdministratorCanChangePolicyAndStaleVersionDoesNotOverwrite() {
    var initial = configuration.read(ADMIN);
    assertEquals(403, failure(() -> configuration.read("capture_editor")));
    assertEquals(
        403,
        failure(() -> configuration.save("capture_owner", false, List.of(), initial.version())));
    var saved = configuration.save(ADMIN, false, List.of("capture.example"), initial.version());
    assertEquals(
        409,
        failure(
            () -> configuration.save(ADMIN, true, List.of("redirect.example"), initial.version())));
    assertEquals(saved, configuration.read(ADMIN));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND"
                + " action='WEB_CAPTURE_CONFIGURATION_UPDATED'",
            Integer.class,
            ADMIN));
  }

  @Test
  void invalidDomainsAndEmptyEnabledPolicyLeaveConfigurationIntact() {
    var before = configuration.read(ADMIN);
    for (String host :
        List.of(
            "*.example.com",
            "http://capture.example",
            "capture.example/path",
            "capture.example:443",
            "127.0.0.1",
            "localhost",
            "-invalid.example",
            "name..example",
            "name.example.",
            "a".repeat(64) + ".example")) {
      assertEquals(
          400, failure(() -> configuration.save(ADMIN, true, List.of(host), before.version())));
    }
    assertEquals(400, failure(() -> configuration.save(ADMIN, true, List.of(), before.version())));
    assertEquals(
        400,
        failure(
            () ->
                configuration.save(
                    ADMIN,
                    true,
                    java.util.Collections.nCopies(51, "capture.example"),
                    before.version())));
    assertEquals(before, configuration.read(ADMIN));
    verifyNoInteractions(client);
  }

  @Test
  void deploymentOffCannotBeEnabledFromDatabaseConfiguration() {
    var closedPolicy = new WebCapturePolicy(false, "capture.example", jdbc);
    var closed = new WebCaptureConfigurationService(closedPolicy, jdbc, accounts, audit);
    assertFalse(closed.read(ADMIN).deploymentEnabled());
    assertEquals(409, failure(() -> closed.save(ADMIN, true, List.of("capture.example"), 0)));
    var saved = closed.save(ADMIN, false, List.of("capture.example"), 0);
    assertFalse(saved.enabled());
    verifyNoInteractions(client);
  }

  @Test
  void closingConfigurationDuringFetchPreventsCommit() throws Exception {
    when(client.get(any(), any(), anyLong()))
        .thenAnswer(
            call -> {
              var row = configuration.read(ADMIN);
              configuration.save(ADMIN, false, row.allowedHosts(), row.version());
              return new WebPageClient.Response(
                  200, null, "<title>延迟页面</title><body>过期配置不写入</body>");
            });
    assertEquals(
        409,
        failure(() -> captures.capture("capture_editor", library, "https://capture.example/")));
    assertEquals(0, documents());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_task t JOIN knowledge_document d ON d.id=t.document_id"
                + " WHERE d.library_id=?",
            Integer.class,
            library));
  }

  @Test
  void disablingAndReenablingStillRejectsTheOldRequestVersion() throws Exception {
    when(client.get(any(), any(), anyLong()))
        .thenAnswer(
            call -> {
              configuration.save(ADMIN, false, List.of("capture.example"), 0);
              configuration.save(ADMIN, true, List.of("capture.example"), 1);
              return new WebPageClient.Response(
                  200, null, "<title>旧请求</title><body>重新启用后也需重新提交</body>");
            });
    assertEquals(
        409,
        failure(() -> captures.capture("capture_editor", library, "https://capture.example/")));
    assertTrue(configuration.read(ADMIN).enabled());
    assertEquals(2, configuration.read(ADMIN).version());
    assertEquals(0, documents());
  }

  @Test
  void removingHostDuringDnsStopsBeforeHttpAndReopenStillInvalidatesOldCapture() throws Exception {
    when(client.resolve(eq("capture.example"), anyLong()))
        .thenAnswer(
            call -> {
              configuration.save(ADMIN, true, List.of("redirect.example"), 0);
              return new java.net.InetAddress[] {java.net.InetAddress.getByName("1.1.1.1")};
            });
    assertEquals(
        409,
        failure(() -> captures.capture("capture_editor", library, "https://capture.example/")));
    verify(client, never()).get(any(), any(), anyLong());
    assertEquals(0, documents());
  }

  @Test
  void adminHttpSettingsRequireCsrfAndResponsesAreUncached() throws Exception {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    String route = "/api/admin/web-capture-configuration";
    mvc.perform(get(route)).andExpect(status().isUnauthorized());
    mvc.perform(get(route).session(session).with(user("capture_editor")))
        .andExpect(status().isForbidden());
    mvc.perform(get(route).session(session).with(user(ADMIN)))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"));
    String body = "{\"enabled\":false,\"allowedHosts\":[\"capture.example\"],\"version\":0}";
    mvc.perform(
            put(route)
                .session(session)
                .with(user(ADMIN))
                .contentType("application/json")
                .content(body))
        .andExpect(status().isForbidden());
    mvc.perform(
            put(route)
                .session(session)
                .with(user(ADMIN))
                .with(csrf())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(1));
    verifyNoInteractions(client);
  }
}
