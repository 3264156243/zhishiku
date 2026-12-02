package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.conversation.GenerationAttemptService;
import cn.zhixu.knowledge.conversation.GenerationControl;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
class GenerationAttemptTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ConversationService conversations;
  @Autowired GenerationAttemptService attempts;
  @Autowired ObjectMapper mapper;
  @MockitoSpyBean AuditService audit;
  String owner, admin;
  long library, conversation;

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      var url = c.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "gen_owner_" + suffix;
    admin = "gen_admin_" + suffix;
    for (String actor : List.of(owner, admin))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          actor,
          actor,
          actor.equals(admin) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "生成状态库", "");
    conversation = conversations.create(owner, library, "生成状态").id();
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM knowledge_conversation WHERE id=?", conversation);
    jdbc.update("DELETE FROM library_member WHERE library_id=?", library);
    jdbc.update("DELETE FROM knowledge_library WHERE id=?", library);
    for (String actor : List.of(owner, admin)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", actor);
      jdbc.update("DELETE FROM app_user WHERE username=?", actor);
    }
  }

  @Test
  void sameConversationHasOneActiveAttemptAndPayloadCannotChange() {
    String key = UUID.randomUUID().toString();
    attempts.begin(owner, conversation, 0, key, "秘密问题", null);
    assertEquals(
        429,
        assertThrows(
                ApiException.class, () -> attempts.begin(owner, conversation, 0, key, "秘密问题", null))
            .status);
    assertEquals(
        429,
        assertThrows(
                ApiException.class,
                () ->
                    attempts.begin(
                        owner, conversation, 0, UUID.randomUUID().toString(), "第二问题", null))
            .status);
    assertEquals(
        409,
        assertThrows(
                ApiException.class, () -> attempts.begin(owner, conversation, 0, key, "不同问题", null))
            .status);
    assertEquals(1, attempts.history(owner, conversation).size());
  }

  @Test
  void historyAndCancellationArePrivateAndNeverContainQuestionText() throws Exception {
    String key = UUID.randomUUID().toString();
    attempts.begin(owner, conversation, 0, key, "秘密问题不回显", null);
    assertEquals(
        404, assertThrows(ApiException.class, () -> attempts.history(admin, conversation)).status);
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> attempts.cancel(admin, conversation, key)).status);
    assertFalse(
        mapper.writeValueAsString(attempts.history(owner, conversation)).contains("秘密问题不回显"));
  }

  @Test
  void stopBeforeModelAndRepeatedStopAreIdempotent() {
    String key = UUID.randomUUID().toString();
    var handle = attempts.begin(owner, conversation, 0, key, "问题", null);
    assertEquals("CANCEL_REQUESTED", attempts.cancel(owner, conversation, key).state());
    assertEquals("CANCEL_REQUESTED", attempts.cancel(owner, conversation, key).state());
    var stopped = assertThrows(GenerationControl.Stopped.class, () -> attempts.running(handle));
    attempts.failed(owner, handle, stopped);
    assertEquals("CANCELLED", attempts.history(owner, conversation).getFirst().state());
    assertEquals("CANCELLED", attempts.cancel(owner, conversation, key).state());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND"
                + " action='GENERATION_CANCEL_REQUESTED'",
            Integer.class,
            owner));
    assertEquals(
        409,
        assertThrows(
                ApiException.class, () -> attempts.begin(owner, conversation, 0, key, "问题", null))
            .status);
  }

  @Test
  void persistedExpiredAttemptCannotCommitAndDoesNotBlockNewAttempts() {
    String key = UUID.randomUUID().toString();
    var handle = attempts.begin(owner, conversation, 0, key, "问题", null);
    attempts.running(handle);
    jdbc.update(
        "UPDATE conversation_generation SET deadline_at=? WHERE id=?",
        Timestamp.from(Instant.now().minusSeconds(1)),
        handle.id());
    assertEquals("TIMED_OUT", attempts.history(owner, conversation).getFirst().state());
    assertEquals(
        504, assertThrows(GenerationControl.Stopped.class, () -> attempts.check(handle)).status);
    attempts.history(owner, conversation);
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='GENERATION_TIMED_OUT'",
            Integer.class,
            owner));
    var newer = attempts.begin(owner, conversation, 0, UUID.randomUUID().toString(), "问题", null);
    assertTrue(newer.id() > handle.id());
  }

  @Test
  void beginAuditFailureDoesNotLeaveAnOrphanActiveAttempt() {
    doThrow(new IllegalStateException("simulated begin audit failure"))
        .when(audit)
        .record(eq(owner), eq("GENERATION_STARTED"), anyString(), any());
    assertThrows(
        IllegalStateException.class,
        () -> attempts.begin(owner, conversation, 0, UUID.randomUUID().toString(), "问题", null));
    assertTrue(attempts.history(owner, conversation).isEmpty());
  }
}
