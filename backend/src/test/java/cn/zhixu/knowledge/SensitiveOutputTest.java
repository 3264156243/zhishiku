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
  @Autowired cn.zhixu.knowledge.notes.NoteService notes;
  @Autowired cn.zhixu.knowledge.notes.NoteSubmissionService submissions;
  @Autowired cn.zhixu.knowledge.notes.NoteWritingSelection selection;

  @Test
  void maskedNotesCannotBeSentToWritingOrReview() {
    long library = content.createLibrary(actor, "接收库", "");
    long id = notes.create(actor, TITLE, TITLE);
    denied(() -> submissions.submit(actor, id, 0, library));
    denied(
        () ->
            selection.validate(
                actor,
                id,
                0,
                0,
                4,
                cn.zhixu.knowledge.notes.NoteWritingSelection.Operation.SUMMARIZE,
                null));
    assertTrue(submissions.list(actor, id).isEmpty());
  }

  @Autowired cn.zhixu.knowledge.notes.NoteAttachmentService attachments;
  @Autowired cn.zhixu.knowledge.content.GovernanceService governance;
  @Autowired cn.zhixu.knowledge.content.RevisionService revisions;

  private long publish() {
    long lib = content.createLibrary(actor, "测试库", "");
    content.member(actor, lib, accounts.require(admin).id(), "REVIEWER");
    long doc = content.upload(actor, lib, PHONE + ".txt", TITLE.getBytes(StandardCharsets.UTF_8));
    content.transition(actor, doc, 0, "submit");
    content.transition(admin, doc, 1, "approve");
    return doc;
  }

  private void denied(org.junit.jupiter.api.function.Executable operation) {
    assertEquals(403, assertThrows(cn.zhixu.knowledge.common.ApiException.class, operation).status);
  }

  @Test
  void originalsNeverStartForRestrictedReaders() throws Exception {
    long doc = publish();
    long rev = content.read(actor, doc).contentRevision();
    assertTrue(read(actor, "/api/documents/" + doc, 200).contains("\"originalRestricted\":true"));
    cn.zhixu.knowledge.storage.DownloadTarget never = (name, size) -> fail("response started");
    denied(() -> governance.download(actor, doc, never));
    denied(() -> governance.preview(actor, doc, rev, 1));
    denied(() -> revisions.download(actor, doc, rev, never));
    denied(() -> revisions.sourcePreview(actor, doc, rev, 1));
    for (String suffix : new String[] {"", "/source"}) {
      String text = read(actor, "/api/documents/" + doc + "/versions/" + rev + suffix, 200);
      assertTrue(text.contains("138＊＊＊＊8000"));
      assertFalse(text.contains(PHONE) || text.contains(ID));
    }
    long note = notes.create(actor, "普通笔记", "内容");
    var file = attachments.add(actor, note, 0, doc, rev).attachments().getFirst();
    denied(() -> attachments.download(actor, note, file.id(), never));
    assertFalse(read(actor, "/api/notes/" + note + "/attachments", 200).contains(PHONE));
    assertFalse(
        read(actor, "/api/notes/" + note + "/export?version=0&attachmentVersion=1", 200)
            .contains(PHONE));
  }

  @Test
  void maskedNotesAreReadOnlyAndMarkdownIsRedacted() throws Exception {
    long id = notes.create(actor, TITLE, TITLE);
    String path = "/api/notes/" + id;
    for (String uri :
        new String[] {
          "/api/notes", path, path + "/history", path + "/history/0", "/api/notes/search"
        }) {
      String text = read(actor, uri, 200);
      assertTrue(text.contains("138＊＊＊＊8000"));
      assertFalse(text.contains(PHONE) || text.contains(ID) || text.contains("蓝鲸计划"));
    }
    assertTrue(read(actor, path, 200).contains("\"masked\":true"));
    assertTrue(read(actor, path, 200).contains("\"archiveRestricted\":true"));
    read(admin, path, 404);
    denied(() -> notes.update(actor, id, "改名", "覆盖", 0));
    assertEquals(TITLE, notes.get(actor, id).content());
    var output = new java.io.ByteArrayOutputStream();
    notes.exportMarkdown(
        actor,
        id,
        0,
        (name, length) -> {
          assertFalse(name.contains(PHONE));
          return output;
        });
    String result = output.toString(StandardCharsets.UTF_8);
    assertTrue(result.contains("138＊＊＊＊8000"));
    assertFalse(result.contains(PHONE) || result.contains(ID) || result.contains("蓝鲸计划"));
    denied(() -> notes.export(actor, id, 0, 0L, true, (name, size) -> fail("archive started")));
    long clean = notes.create(actor, "资料", "未命中");
    assertEquals("新内容", notes.update(actor, clean, "资料", "新内容", 0).content());
  }

  @Test
  void exemptOwnerCanDownloadButCannotReadForeignNotes() throws Exception {
    long library = content.createLibrary(admin, "管理库", "");
    content.member(admin, library, accounts.require(actor).id(), "REVIEWER");
    long doc = content.upload(admin, library, "测试.txt", TITLE.getBytes(StandardCharsets.UTF_8));
    content.transition(admin, doc, 0, "submit");
    content.transition(actor, doc, 1, "approve");
    var output = new java.io.ByteArrayOutputStream();
    governance.download(admin, doc, (name, size) -> output);
    assertEquals(TITLE, output.toString(StandardCharsets.UTF_8));
    read(admin, "/api/notes/" + notes.create(actor, TITLE, TITLE), 404);
  }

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
