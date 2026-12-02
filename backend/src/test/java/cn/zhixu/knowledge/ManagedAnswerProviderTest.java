package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.model.ManagedAnswerProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(
    properties = {
      "spring.config.import=",
      "knowledge.bootstrap.password=",
      "knowledge.answer.management-enabled=true",
      "knowledge.answer.approved-endpoints=https://one.example.test/v1,https://two.example.test/v1",
      "knowledge.answer.encryption-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
    })
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Transactional
class ManagedAnswerProviderTest {
  private static final String KEY = "fixture-private-key";
  private static final String FIRST = "https://one.example.test/v1";
  private static final String MODEL = "fixture-model";
  @Autowired JdbcTemplate jdbc;
  @Autowired ManagedAnswerProvider provider;
  @Autowired ContentService content;
  @Autowired MockMvc mvc;
  long library;

  @BeforeEach
  void fixture() {
    jdbc.update(
        """
        INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES
        ('test_provider_admin','unused','管理员','ADMIN'),('test_provider_user','unused','员工','USER')
        """);
    library = content.createLibrary("test_provider_admin", "接口隔离测试库", "");
  }

  @Test
  void providesWriteOnlySecretAndRejectsUnapprovedTargets() throws Exception {
    var saved = provider.save("test_provider_admin", 0, FIRST, MODEL, library, KEY);
    assertTrue(saved.keyConfigured());
    assertFalse(saved.tested());
    String ciphertext =
        jdbc.queryForObject(
            "SELECT encrypted_key FROM managed_answer_provider WHERE id=1", String.class);
    assertNotNull(ciphertext);
    assertFalse(ciphertext.contains(KEY));
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () ->
                    provider.save(
                        "test_provider_admin", 1, "https://127.0.0.1/v1", MODEL, library, KEY))
            .status);
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () ->
                    provider.save(
                        "test_provider_admin",
                        1,
                        "https://two.example.test/v1",
                        MODEL,
                        library,
                        null))
            .status);
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> provider.enable("test_provider_admin", 1, true))
            .status);
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(
            get("/api/admin/answer-provider").with(user("test_provider_admin")).session(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.keyConfigured").value(true))
        .andExpect(jsonPath("$.encryptedKey").doesNotExist())
        .andExpect(jsonPath("$.apiKey").doesNotExist());
    mvc.perform(get("/api/admin/answer-provider").with(user("test_provider_user")).session(session))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/admin/answer-provider/activation")
                .with(user("test_provider_admin"))
                .session(session))
        .andExpect(status().isForbidden());
  }

  @Test
  void verifiedConfigurationControlsOnlyDesignatedLibraryAndRejectsCiphertextTampering() {
    provider.save("test_provider_admin", 0, FIRST, MODEL, library, KEY);
    jdbc.update("UPDATE managed_answer_provider SET tested=TRUE WHERE id=1");
    var enabled = provider.enable("test_provider_admin", 1, true);
    assertTrue(enabled.enabled());
    assertEquals(MODEL, provider.select(library).engine());
    assertTrue(provider.select(library + 1).simulated());
    assertEquals(
        409,
        assertThrows(
                ApiException.class,
                () -> provider.save("test_provider_admin", 2, FIRST, MODEL, library, "replacement"))
            .status);
    jdbc.update("UPDATE managed_answer_provider SET engine='tampered-model' WHERE id=1");
    assertEquals(503, assertThrows(ApiException.class, () -> provider.select(library)).status);
    assertFalse(provider.enable("test_provider_admin", 2, false).enabled());
    assertTrue(provider.select(library).simulated());
  }
}
