package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.content.LibraryPermissionService;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.search.FulltextSearchService;
import java.nio.charset.StandardCharsets;
import java.util.List;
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

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Transactional
class EnterpriseLibraryTest {
  static final String ADMIN = "enterprise_admin_test";
  static final String EMPLOYEE = "enterprise_reader_test";
  static final String REVIEWER = "enterprise_review_test";
  static final String MARKER = "EnterpriseReadMarker78";

  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ContentRepository repository;
  @Autowired GovernanceService governance;
  @Autowired LibraryPermissionService permissions;
  @Autowired FulltextSearchService search;
  @Autowired ConversationService conversations;
  @Autowired AccountService accounts;
  @Autowired MockMvc mvc;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      var url = connection.getMetaData().getURL();
      assertTrue(url.startsWith("jdbc:h2:mem:")
          || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    for (String actor : List.of(ADMIN, EMPLOYEE, REVIEWER)) {
      jdbc.update("""
          INSERT INTO app_user(username,password_hash,display_name,system_role)
          VALUES (?,'unused',?,?)
          """, actor, actor, actor.equals(ADMIN) ? "ADMIN" : "USER");
    }
  }

  MockHttpSession session() {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    return session;
  }

  long id(String actor) {
    return accounts.require(actor).id();
  }

  long create(String visibility) {
    return content.createLibrary(ADMIN, "企业知识库测试", "", "ENTERPRISE", null, visibility);
  }

  long upload(long library, String name, String body) {
    return content.upload(ADMIN, library, name, body.getBytes(StandardCharsets.UTF_8));
  }

  void publish(long library, long document) {
    content.member(ADMIN, library, id(REVIEWER), "REVIEWER");
    content.transition(ADMIN, document, 0, "submit");
    content.transition(REVIEWER, document, 1, "approve");
  }

  int failure(Runnable run) {
    return assertThrows(ApiException.class, run::run).status;
  }

  @Test
  void onlyAdministratorCanCreateWithExplicitVisibility() throws Exception {
    mvc.perform(get("/api/libraries/creation-options").with(user(ADMIN)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.types[?(@.libraryType == 'ENTERPRISE')].visibilities[0]").isArray());
    assertEquals(1, content.libraryCreationOptions(EMPLOYEE).types().size());
    String body = """
        {"name":"制度库","description":"","libraryType":"ENTERPRISE","visibility":"ENTERPRISE_MEMBERS"}
        """;
    mvc.perform(post("/api/libraries").with(user(EMPLOYEE)).session(session()).with(csrf())
        .contentType("application/json").content(body)).andExpect(status().isForbidden());
    assertEquals(400, failure(() -> create(null)));
    assertEquals(400, failure(() -> create("OWNER_ONLY")));
    assertEquals(400, failure(() -> content.createLibrary(
        ADMIN, "部门条件错误", "", "ENTERPRISE", 1L, "ENTERPRISE_MEMBERS")));
    mvc.perform(post("/api/libraries").with(user(ADMIN)).session(session()).with(csrf())
        .contentType("application/json").content(body)).andExpect(status().isOk());
    var library = content.libraries(EMPLOYEE).getFirst();
    assertEquals("ENTERPRISE", library.libraryType());
    assertEquals("ENTERPRISE_MEMBERS", library.visibility());
    assertEquals(id(ADMIN), library.ownerId());
    assertEquals(List.of("READ"), library.permissions());
    assertEquals(1L, jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='LIBRARY_ENTERPRISE_READ_ENABLED'",
        Long.class, ADMIN));
  }

  @Test
  void employeeCanReadPublishedContentButNeedsSeparateWriteAndDownloadGrants() throws Exception {
    long library = create("ENTERPRISE_MEMBERS");
    long doc = upload(library, "enterprise.txt", MARKER);
    assertEquals(404, failure(() -> content.read(EMPLOYEE, doc)));
    assertTrue(content.documents(EMPLOYEE, library).isEmpty());
    publish(library, doc);
    assertEquals(doc, content.read(EMPLOYEE, doc).id());
    assertEquals(1, search.search(EMPLOYEE, MARKER, null, null, null, 1, 20, "exact").total());
    assertEquals(library, conversations.create(EMPLOYEE, library, "企业问答").libraryId());
    assertEquals(403, failure(() ->
        content.upload(EMPLOYEE, library, "blocked.txt", new byte[] {1})));
    mvc.perform(post("/api/documents/{id}/download", doc).with(user(EMPLOYEE)).session(session())
        .with(csrf())).andExpect(status().isForbidden());
    content.member(ADMIN, library, id(EMPLOYEE), "EDITOR", true);
    assertEquals(1, content.libraries(EMPLOYEE).size());
    assertTrue(repository.canDownload(library, id(EMPLOYEE)));
    assertTrue(repository.has(library, id(EMPLOYEE), "EDIT"));
    content.revoke(ADMIN, library, id(EMPLOYEE));
    assertEquals(List.of("READ"), repository.permissions(library, id(EMPLOYEE)));
  }

  @Test
  void visibilityRemainsBoundToMembershipAndDocumentRestrictions() {
    long closed = create("EXPLICIT_MEMBERS");
    assertTrue(content.libraries(EMPLOYEE).isEmpty());
    long doc = upload(closed, "members.txt", "explicit");
    publish(closed, doc);
    assertEquals(404, failure(() -> content.read(EMPLOYEE, doc)));
    long open = create("ENTERPRISE_MEMBERS");
    long openDoc = upload(open, "restricted.txt", MARKER);
    publish(open, openDoc);
    governance.access(ADMIN, openDoc, true, List.of(id(ADMIN)), 2);
    assertEquals(404, failure(() -> content.read(EMPLOYEE, openDoc)));
    assertEquals(0, search.search(EMPLOYEE, MARKER, null, null, null, 1, 20, "exact").total());
    long employee = id(EMPLOYEE);
    accounts.enabled(ADMIN, employee, false);
    assertTrue(repository.libraries(employee).isEmpty());
    assertEquals(401, failure(() -> content.read(EMPLOYEE, openDoc)));
    accounts.enabled(ADMIN, employee, true);
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE id=?", employee);
    assertTrue(repository.libraries(employee).isEmpty());
  }

  @Test
  void companyReadIsAlsoRecognizedByDerivedDocumentProvenance() {
    long source = create("ENTERPRISE_MEMBERS");
    long target = content.createLibrary(ADMIN, "限定成员目标库", "");
    content.member(ADMIN, target, id(EMPLOYEE), "READER");
    long doc = upload(target, "derived.txt", "企业来源说明");
    publish(target, doc);
    jdbc.update("INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        doc, source);
    assertEquals(doc, content.read(EMPLOYEE, doc).id());
    governance.lifecycle(ADMIN, source, "delete", 0);
    assertEquals(404, failure(() -> content.read(EMPLOYEE, doc)));
  }

  @Test
  void changingVisibilityUpdatesSearchAndConversationsButPreservesDocumentRules() {
    long library = create("EXPLICIT_MEMBERS");
    long visible = upload(library, "visible.txt", MARKER);
    publish(library, visible);
    long restricted = upload(library, "restricted.txt", "Restricted " + MARKER);
    publish(library, restricted);
    governance.access(ADMIN, restricted, true, List.of(id(ADMIN)), 2);
    long draft = upload(library, "draft.txt", "Draft " + MARKER);
    assertEquals(404, failure(() -> content.read(EMPLOYEE, visible)));

    long before = jdbc.queryForObject(
        "SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
    var reviewerPermissions = repository.permissions(library, id(REVIEWER));
    permissions.enterpriseVisibility(ADMIN, 0, library, "ENTERPRISE_MEMBERS", before);
    assertEquals(List.of("READ"), repository.permissions(library, id(EMPLOYEE)));
    assertEquals(visible, content.read(EMPLOYEE, visible).id());
    assertEquals(404, failure(() -> content.read(EMPLOYEE, restricted)));
    assertEquals(404, failure(() -> content.read(EMPLOYEE, draft)));
    assertEquals(1, search.search(EMPLOYEE, MARKER, library, null, null, 1, 20, "exact").total());
    var conversation = conversations.create(EMPLOYEE, library, "范围变更测试");
    assertEquals(library, conversations.detail(EMPLOYEE, conversation.id()).conversation().libraryId());

    permissions.enterpriseVisibility(ADMIN, 0, library, "EXPLICIT_MEMBERS", before + 1);
    assertTrue(content.libraries(EMPLOYEE).isEmpty());
    assertEquals(404, failure(() -> content.read(EMPLOYEE, visible)));
    assertEquals(0, search.search(EMPLOYEE, MARKER, null, null, null, 1, 20, "exact").total());
    assertEquals(404, failure(() -> conversations.detail(EMPLOYEE, conversation.id())));
    assertEquals(reviewerPermissions, repository.permissions(library, id(REVIEWER)));
  }

  @Test
  void narrowingPreservesIndependentGrantsAndRechecksDerivedSources() {
    long source = create("ENTERPRISE_MEMBERS");
    long target = content.createLibrary(ADMIN, "来源校验目标", "");
    content.member(ADMIN, target, id(EMPLOYEE), "READER");
    long doc = upload(target, "derived-visibility.txt", "范围变更联动校验");
    publish(target, doc);
    jdbc.update("INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        doc, source);
    assertEquals(doc, content.read(EMPLOYEE, doc).id());
    content.member(ADMIN, source, id(REVIEWER), "EDITOR", true);
    jdbc.update("INSERT INTO department(code,name) VALUES ('enterprisedep','企业共享专项部门')");
    long department = jdbc.queryForObject(
        "SELECT id FROM department WHERE code='enterprisedep'", Long.class);
    accounts.updateProfile(ADMIN, id(REVIEWER), REVIEWER, department, 0);
    repository.insertDepartmentGrant(source, department, "READER", false);

    permissions.enterpriseVisibility(ADMIN, 0, source, "EXPLICIT_MEMBERS", 0);
    assertEquals(404, failure(() -> content.read(EMPLOYEE, doc)));
    assertEquals(List.of("READ", "EDIT", "DOWNLOAD"), repository.permissions(source, id(REVIEWER)));
    content.revoke(ADMIN, source, id(REVIEWER));
    assertEquals(List.of("READ"), repository.permissions(source, id(REVIEWER)));
    permissions.enterpriseVisibility(ADMIN, 0, source, "ENTERPRISE_MEMBERS", 1);
    assertEquals(doc, content.read(EMPLOYEE, doc).id());
  }

  @Test
  void visibilityUpdateRequiresActiveEnterpriseAndCurrentAdministratorSession() {
    long library = create("EXPLICIT_MEMBERS");
    permissions.member(ADMIN, library, id(EMPLOYEE), List.of("READ", "MANAGE"));
    assertEquals(403, failure(() ->
        permissions.enterpriseVisibility(EMPLOYEE, 0, library, "ENTERPRISE_MEMBERS", 1)));
    assertEquals(401, failure(() ->
        permissions.enterpriseVisibility(ADMIN, 1, library, "ENTERPRISE_MEMBERS", 1)));
    long personal = content.createLibrary(ADMIN, "个人库", "", "PERSONAL", null, "OWNER_ONLY");
    assertEquals(400, failure(() ->
        permissions.enterpriseVisibility(ADMIN, 0, personal, "ENTERPRISE_MEMBERS", 0)));
    assertEquals(400, failure(() ->
        permissions.enterpriseVisibility(ADMIN, 0, library, "DEPARTMENT_MEMBERS", 1)));
    governance.lifecycle(ADMIN, library, "archive", 1);
    assertEquals(409, failure(() ->
        permissions.enterpriseVisibility(ADMIN, 0, library, "ENTERPRISE_MEMBERS", 2)));
    governance.lifecycle(ADMIN, library, "delete", 2);
    assertEquals(404, failure(() ->
        permissions.enterpriseVisibility(ADMIN, 0, library, "ENTERPRISE_MEMBERS", 3)));
    assertTrue(auditChanges(library).isEmpty());
  }

  @Test
  void visibilityHttpContractRequiresCsrfAndVersionAndAuditsOnlyChanges() throws Exception {
    long library = create("EXPLICIT_MEMBERS");
    String path = "/api/libraries/{id}/enterprise-visibility";
    String widen = """
        {"visibility":"ENTERPRISE_MEMBERS","version":0}
        """;
    mvc.perform(put(path, library).with(user(ADMIN)).session(session())
        .contentType("application/json").content(widen)).andExpect(status().isForbidden());
    mvc.perform(put(path, library).with(user(ADMIN)).session(session()).with(csrf())
        .contentType("application/json").content("{\"visibility\":\"ENTERPRISE_MEMBERS\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(put(path, library).with(user(EMPLOYEE)).session(session()).with(csrf())
        .contentType("application/json").content(widen)).andExpect(status().isForbidden());
    mvc.perform(put(path, library).with(user(ADMIN)).session(session()).with(csrf())
        .contentType("application/json").content(widen)).andExpect(status().isOk());
    assertEquals(List.of("LIBRARY_ENTERPRISE_VISIBILITY_WIDENED"), auditChanges(library));

    permissions.enterpriseVisibility(ADMIN, 0, library, "ENTERPRISE_MEMBERS", 1);
    assertEquals(409, failure(() ->
        permissions.enterpriseVisibility(ADMIN, 0, library, "EXPLICIT_MEMBERS", 0)));
    assertEquals(1, content.libraries(EMPLOYEE).getFirst().version());
    permissions.enterpriseVisibility(ADMIN, 0, library, "EXPLICIT_MEMBERS", 1);
    assertEquals(List.of("LIBRARY_ENTERPRISE_VISIBILITY_WIDENED",
        "LIBRARY_ENTERPRISE_VISIBILITY_RESTRICTED"), auditChanges(library));
    String history = "$[?(@.resourceId == '" + library
        + "' && @.action == 'LIBRARY_ENTERPRISE_VISIBILITY_RESTRICTED')]";
    mvc.perform(get("/api/admin/audit").with(user(ADMIN)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath(history + ".resourceType", hasItem("LIBRARY")))
        .andExpect(jsonPath(history + ".actor", hasItem(ADMIN)))
        .andExpect(jsonPath(history + ".createdAt").isNotEmpty());
  }

  private List<String> auditChanges(long library) {
    return jdbc.queryForList(
        "SELECT action FROM audit_event WHERE actor=? AND resource_type='LIBRARY' AND resource_id=?"
            + " AND action LIKE 'LIBRARY_ENTERPRISE_VISIBILITY_%' ORDER BY id",
        String.class, ADMIN, Long.toString(library));
  }
}
