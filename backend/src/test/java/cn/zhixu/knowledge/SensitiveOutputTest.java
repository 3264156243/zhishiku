package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.security.SensitiveOutput;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
    properties = {
      "spring.config.import=",
      "knowledge.bootstrap.password=",
      "knowledge.answer.query-rewrite-enabled=false",
      "knowledge.mask.enabled=true",
      "knowledge.mask.revision=7",
      "knowledge.mask.terms=蓝鲸计划|计划组",
      "knowledge.mask.exempt-admin=true"
    })
@ActiveProfiles("test")
@AutoConfigureMockMvc
class SensitiveOutputTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ConversationService conversations;
  @Autowired ContentService content;
  @Autowired AccountService accounts;
  @Autowired AuditService audit;
  @Autowired MockMvc mvc;
  @Autowired SensitiveOutput policy;
  String actor, admin;

  @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
  cn.zhixu.knowledge.conversation.MockAnswerModel model;

  @Test
  void streamBeforeFrameSplit() throws Exception {
    long lib = content.createLibrary(actor, "流式问答库", "");
    content.member(actor, lib, accounts.require(admin).id(), "REVIEWER");
    long doc = content.upload(actor, lib, "差旅制度.txt", "差旅制度".getBytes(StandardCharsets.UTF_8));
    content.transition(actor, doc, 0, "submit");
    content.transition(admin, doc, 1, "approve");
    long id = conversations.create(actor, lib, "流式回答").id();
    org.mockito.Mockito.doReturn("答".repeat(251) + TITLE).when(model).answer();
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", accounts.require(actor).authVersion());
    session.setAttribute("accountName", actor);
    session.setMaxInactiveInterval(1800);
    var body =
        mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                        "/api/conversations/" + id + "/turns/stream")
                    .contentType("application/json")
                    .accept("text/event-stream", "application/json")
                    .content(
                        "{\"version\":0,\"requestId\":\""
                            + UUID.randomUUID()
                            + "\",\"question\":\"差旅\"}")
                    .with(user(actor))
                    .with(
                        org.springframework.security.test.web.servlet.request
                            .SecurityMockMvcRequestPostProcessors.csrf())
                    .session(session))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString(StandardCharsets.UTF_8);
    assertTrue(body.contains("event: done"));
    assertTrue(body.contains("138＊＊＊＊8000"));
    assertFalse(body.contains(PHONE) || body.contains(ID) || body.contains("蓝鲸计划"));
  }

  static final String PHONE = "13800138000",
      ID = "11010519491231002X",
      TITLE = "蓝鲸计划组 " + PHONE + " " + ID;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Disposable database only");
    }
    actor = "masked_" + UUID.randomUUID().toString().substring(0, 8);
    admin = "admin_" + actor;
    for (String name : new String[] {actor, admin})
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          name,
          name,
          name.equals(actor) ? "USER" : "ADMIN");
  }

  String read(String name, String uri, int expected) throws Exception {
    var session = new MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, name));
    return mvc.perform(get(uri).with(user(name)).session(session))
        .andExpect(status().is(expected))
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
  }

  @Test
  void roleAndBoundaries() {
    assertEquals(TITLE, policy.projection(admin).mask(TITLE));
    assertEquals("＊＊＊＊＊ 138＊＊＊＊8000 110＊＊＊＊＊＊＊＊＊＊＊＊＊2X", policy.projection(actor).mask(TITLE));
    String similar = "913800138000 138001380001 12000138000 11010519491331002X";
    assertEquals(similar, policy.projection(actor).mask(similar));
  }

  @Test
  void selectiveDisableAndInvalidConfiguration() {
    var changed = new SensitiveOutput(accounts, audit, true, false, true, false, "蓝鲸计划|a.b", 8);
    var result = changed.projection(admin).mask(TITLE + " a.b axb");
    assertTrue(result.contains(PHONE));
    assertFalse(result.contains(ID));
    assertTrue(result.endsWith("＊＊＊ axb"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new SensitiveOutput(accounts, audit, true, false, false, false, "", 9));
  }

  @Test
  void historyExportAndAudit() throws Exception {
    long lib = content.createLibrary(actor, "制度库", "");
    long id = conversations.create(actor, lib, TITLE).id();
    conversations.send(actor, id, 0, UUID.randomUUID().toString(), TITLE);
    String path = "/api/conversations/" + id;
    for (String uri : new String[] {"/api/conversations", path, path + "/export?version=1"}) {
      String body = read(actor, uri, 200);
      assertTrue(body.contains("138＊＊＊＊8000"));
      assertFalse(body.contains(PHONE) || body.contains(ID) || body.contains("蓝鲸计划"));
    }
    read(admin, path, 404);
    var entries =
        jdbc.queryForList(
            "SELECT resource_id FROM audit_event WHERE actor=? AND"
                + " action='SENSITIVE_OUTPUT_MASKED'",
            String.class,
            actor);
    assertEquals(3, entries.size());
    assertTrue(entries.stream().allMatch(s -> s.equals("v7:PHONE:ID:TERM")));
    conversations.update(actor, id, 1, policy.projection(actor).mask(TITLE), "ARCHIVED");
    assertEquals(TITLE, conversations.detail(actor, id).conversation().title());
  }

  @Test
  void authorizedSearchAndEvidence() throws Exception {
    long lib = content.createLibrary(actor, "搜索库", "");
    content.member(actor, lib, accounts.require(admin).id(), "REVIEWER");
    long doc =
        content.upload(actor, lib, "差旅制度.txt", ("差旅制度 " + TITLE).getBytes(StandardCharsets.UTF_8));
    content.transition(actor, doc, 0, "submit");
    content.transition(admin, doc, 1, "approve");
    assertTrue(read(actor, "/api/documents/" + doc, 200).contains("138＊＊＊＊8000"));
    assertTrue(read(admin, "/api/documents/" + doc, 200).contains(PHONE));
    String query = "?libraryId=" + lib + "&q=差旅";
    for (String route : new String[] {"/api/search/quick", "/api/search/fulltext"}) {
      String result = read(actor, route + query, 200);
      assertTrue(result.contains("138＊＊＊＊8000"));
      assertFalse(result.contains(PHONE) || result.contains(ID));
      assertTrue(read(admin, route + query, 200).contains(PHONE));
    }
    long id = conversations.create(actor, lib, "引用测试").id();
    var detail = conversations.send(actor, id, 0, UUID.randomUUID().toString(), "差旅");
    String path = "/api/conversations/" + id;
    for (String uri :
        new String[] {
          path,
          path + "/export?version=1",
          path + "/turns/" + detail.turns().getFirst().id() + "/citations/0"
        }) {
      String body = read(actor, uri, 200);
      assertTrue(body.contains("138＊＊＊＊8000"));
      assertFalse(body.contains(PHONE) || body.contains(ID) || body.contains("蓝鲸计划"));
    }
  }
}
