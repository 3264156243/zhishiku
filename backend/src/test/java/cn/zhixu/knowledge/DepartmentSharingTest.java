package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.DepartmentSharingService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.organization.OrganizationService;
import cn.zhixu.knowledge.search.PersonalSearchService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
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
class DepartmentSharingTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc mvc;
  @Autowired ContentService content;
  @Autowired ContentRepository repository;
  @Autowired DepartmentSharingService shares;
  @Autowired GovernanceService governance;
  @Autowired AccountService accounts;
  @Autowired OrganizationService organization;
  @Autowired ConversationService conversations;
  @Autowired PersonalSearchService personalSearch;

  String owner, reviewer, reader, child, admin, term;
  long library, department, subdepartment, document, readerId;
  String route;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    term = "sharedpolicy" + suffix;
    department = department("share-" + suffix, null);
    subdepartment = department("share-child-" + suffix, department);
    owner = "share_owner_" + suffix;
    reviewer = "share_reviewer_" + suffix;
    reader = "share_reader_" + suffix;
    child = "share_child_" + suffix;
    admin = "share_admin_" + suffix;
    account(owner, null, "USER");
    long reviewerId = account(reviewer, null, "USER");
    readerId = account(reader, department, "USER");
    account(child, subdepartment, "USER");
    account(admin, null, "ADMIN");
    library = content.createLibrary(owner, "部门共享测试", "");
    route = "/api/libraries/" + library + "/department-shares";
    content.member(owner, library, reviewerId, "REVIEWER");
    document = content.upload(owner, library, "制度.txt", bytes(term));
    content.transition(owner, document, 0, "submit");
    content.transition(reviewer, document, 1, "approve");
  }

  private byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private long department(String code, Long parent) {
    jdbc.update("INSERT INTO department(code,name,parent_id) VALUES (?,?,?)", code, code, parent);
    return jdbc.queryForObject("SELECT id FROM department WHERE code=?", Long.class, code);
  }

  private long account(String name, Long team, String role) {
    jdbc.update(
        """
        INSERT INTO app_user(username,password_hash,display_name,system_role,department_id)
        VALUES (?,'unused',?,?,?)
        """,
        name,
        name,
        role,
        team);
    return accounts.require(name).id();
  }

  private MockHttpSession session() {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    return session;
  }

  private void save(String role, boolean canDownload) {
    shares.save(
        owner, library, department, role, canDownload, shares.directory(owner, library).version());
  }

  private int failure(Runnable action) {
    return assertThrows(ApiException.class, action::run).status;
  }

  private long departmentLibrary(long id) {
    return content.createLibrary(admin, "部门知识库", "", "DEPARTMENT", id, null);
  }

  @Test
  void typedCreationOptionsAndDefaultMembershipRequireAdministrator() throws Exception {
    String scope =
        """
        {"name":"部门制度库","description":"","libraryType":"DEPARTMENT","departmentId":%d}
        """
            .formatted(department);
    mvc.perform(get("/api/libraries/creation-options").with(user(reader)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.types.length()").value(1));
    mvc.perform(get("/api/libraries/creation-options").with(user(admin)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.types[1].libraryType").value("DEPARTMENT"))
        .andExpect(
            jsonPath(
                "$.types[1].departmentIds",
                org.hamcrest.Matchers.hasItems(
                    Math.toIntExact(department), Math.toIntExact(subdepartment))));
    mvc.perform(
            post("/api/libraries")
                .with(user(reader))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(scope))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/libraries")
                .with(user(admin))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(scope))
        .andExpect(status().isOk());

    var typed = content.libraries(reader).getFirst();
    assertEquals("DEPARTMENT", typed.libraryType());
    assertEquals("DEPARTMENT_MEMBERS", typed.visibility());
    assertEquals(department, typed.departmentId());
    assertEquals(
        1,
        repository.manageable(accounts.require(admin).id()).stream()
            .filter(
                row ->
                    row.id() == typed.id() && typed.departmentName().equals(row.departmentName()))
            .count());
    assertEquals(accounts.require(admin).id(), typed.ownerId());
    assertEquals("INDEPENDENT_REVIEW", typed.publishMode());
    assertEquals(List.of("READ"), typed.permissions());
    assertFalse(typed.canDownload());
    assertTrue(content.libraries(child).isEmpty());
    assertEquals(400, failure(() -> departmentLibrary(Long.MAX_VALUE)));
    assertEquals(
        400, failure(() -> content.createLibrary(admin, "无归属", "", "DEPARTMENT", null, null)));
    assertEquals(
        400,
        failure(
            () ->
                content.createLibrary(
                    admin, "无效范围", "", "DEPARTMENT", department, "ENTERPRISE_MEMBERS")));
    assertEquals(1, content.libraries(reader).size());
  }

  @Test
  void typedDepartmentReassignmentUsesEffectiveReadAndKeepsExplicitGrants() {
    long typed = departmentLibrary(department);
    content.member(admin, typed, accounts.require(reviewer).id(), "REVIEWER");
    long id = content.upload(admin, typed, "dept.txt", bytes(term));
    content.transition(admin, id, 0, "submit");
    content.transition(reviewer, id, 1, "approve");
    assertEquals(id, content.read(reader, id).id());
    var saved = conversations.create(reader, typed, "部门库问答");
    personalSearch.favorite(reader, id);

    accounts.updateProfile(admin, readerId, reader, subdepartment, 0);
    assertTrue(content.libraries(reader).isEmpty());
    assertTrue(content.search(reader, term).isEmpty());
    assertTrue(personalSearch.favorites(reader).isEmpty());
    assertEquals(404, failure(() -> content.read(reader, id)));
    assertEquals(404, failure(() -> conversations.detail(reader, saved.id())));

    content.member(admin, typed, readerId, "READER");
    assertEquals(id, content.read(reader, id).id());
    accounts.updateProfile(admin, readerId, reader, department, 1);
    accounts.updateProfile(admin, readerId, reader, subdepartment, 2);
    assertEquals(id, content.read(reader, id).id());
    governance.access(admin, id, true, List.of(accounts.require(admin).id()), 2);
    assertEquals(404, failure(() -> content.read(reader, id)));
  }

  @Test
  void departmentBindingRemainsWhenDefaultGrantIsRevoked() {
    long emptyTeam = department("bound-" + UUID.randomUUID().toString().substring(0, 8), null);
    long typed = departmentLibrary(emptyTeam);
    shares.revoke(admin, typed, emptyTeam, 0);
    var detail = content.libraries(admin).getFirst();
    assertEquals(emptyTeam, detail.departmentId());
    assertEquals("EXPLICIT_MEMBERS", detail.visibility());
    assertEquals(409, failure(() -> organization.delete(admin, emptyTeam, 0)));
  }

  @Test
  void ownerManagementRequiresCsrfAndRejectsStaleOrPrivilegedUpdates() throws Exception {
    for (String actor : List.of(reader, reviewer)) {
      mvc.perform(get(route).with(user(actor)).session(session()))
          .andExpect(status().is4xxClientError());
      mvc.perform(get(route + "/candidates").with(user(actor)).session(session()))
          .andExpect(status().is4xxClientError());
    }
    mvc.perform(get(route).with(user(admin)).session(session())).andExpect(status().isOk());
    assertTrue(content.libraries(admin).isEmpty());
    mvc.perform(
            get(route + "/candidates").with(user(owner)).session(session()).param("q", "share-"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].memberCount").doesNotExist());
    long version = shares.directory(owner, library).version();
    String body =
        """
        {"departmentId":%d,"role":"READER","version":%d}
        """
            .formatted(department, version);
    mvc.perform(
            put(route)
                .with(user(owner))
                .session(session())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isForbidden());
    mvc.perform(
            put(route)
                .with(user(owner))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isOk());
    assertFalse(shares.directory(owner, library).grants().getFirst().canDownload());
    assertEquals(409, failure(() -> shares.revoke(owner, library, department, version)));
    assertEquals(400, failure(() -> save("OWNER", true)));
    assertEquals(400, failure(() -> save("REVIEWER", true)));
    assertEquals(version + 1, shares.directory(owner, library).version());
  }

  @Test
  void exactDepartmentReadPermissionCoversListSearchAndDownload() throws Exception {
    save("READER", false);
    assertEquals("READER", content.libraries(reader).getFirst().memberRole());
    assertTrue(content.libraries(child).isEmpty());
    assertTrue(content.libraries(admin).isEmpty());
    mvc.perform(
            get("/api/libraries/" + library + "/documents").with(user(reader)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(document));
    mvc.perform(
            get("/api/search/fulltext")
                .with(user(reader))
                .session(session())
                .param("q", term)
                .param("mode", "exact")
                .param("libraryId", Long.toString(library)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].id").value(document));
    String path = "/api/documents/" + document;
    mvc.perform(get(path).with(user(reader)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content").value(term));
    mvc.perform(post(path + "/download").with(user(reader)).session(session()).with(csrf()))
        .andExpect(status().isForbidden());
    save("READER", true);
    mvc.perform(post(path + "/download").with(user(reader)).session(session()).with(csrf()))
        .andExpect(status().isOk())
        .andExpect(content().bytes(bytes(term)));
    mvc.perform(get(path).with(user(child)).session(session())).andExpect(status().isNotFound());
    assertEquals(
        403, failure(() -> content.upload(reader, library, "blocked.txt", bytes("blocked"))));
  }

  @Test
  void directMembershipOverridesInheritedEditingAndDownloadWithoutDuplicatingRows() {
    save("EDITOR", true);
    assertEquals("EDITOR", repository.role(library, readerId));
    long draft =
        content.upload(reader, library, "department-edit.txt", bytes("department editing"));
    assertEquals("DRAFT", content.read(reader, draft).status());
    content.transition(reader, draft, 0, "submit");
    assertEquals(403, failure(() -> content.transition(reader, draft, 1, "approve")));
    content.member(owner, library, readerId, "READER", false);
    assertEquals(1, content.libraries(reader).size());
    assertEquals("READER", repository.role(library, readerId));
    assertFalse(repository.canDownload(library, readerId));
    content.revoke(owner, library, readerId);
    assertEquals("EDITOR", repository.role(library, readerId));
    assertTrue(repository.canDownload(library, readerId));
  }

  @Test
  void documentWhitelistAndFlattenedSourceScopeStillApply() {
    save("READER", false);
    long derived = content.upload(owner, library, "derived.txt", bytes("derived data"));
    content.transition(owner, derived, 0, "submit");
    content.transition(reviewer, derived, 1, "approve");
    long source = content.createLibrary(owner, "未授权来源库", "");
    jdbc.update(
        "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        derived,
        source);
    assertEquals(404, failure(() -> content.read(reader, derived)));
    shares.save(owner, source, department, "READER", false, 0);
    assertEquals(derived, content.read(reader, derived).id());
    governance.access(owner, document, true, List.of(accounts.require(owner).id()), 2);
    assertEquals(404, failure(() -> content.read(reader, document)));
    assertEquals(
        List.of(derived),
        content.documents(reader, library).stream().map(ContentRepository.Summary::id).toList());
  }

  @Test
  void reassignmentAndRevokeHideOldLinksFavoritesAndConversations() throws Exception {
    save("EDITOR", true);
    var conversation = conversations.create(reader, library, "部门会话");
    personalSearch.favorite(reader, document);
    assertEquals(1, conversations.list(reader).size());
    assertEquals(1, personalSearch.favorites(reader).size());
    accounts.updateProfile(admin, readerId, reader, subdepartment, 0);
    assertTrue(content.libraries(reader).isEmpty());
    assertTrue(conversations.list(reader).isEmpty());
    assertTrue(personalSearch.favorites(reader).isEmpty());
    assertEquals(404, failure(() -> conversations.detail(reader, conversation.id())));
    assertTrue(content.search(reader, term).isEmpty());
    mvc.perform(
            post("/api/documents/" + document + "/download")
                .with(user(reader))
                .session(session())
                .with(csrf()))
        .andExpect(status().isNotFound());
    accounts.updateProfile(admin, readerId, reader, department, 1);
    assertEquals(document, content.read(reader, document).id());
    shares.revoke(owner, library, department, shares.directory(owner, library).version());
    assertTrue(content.libraries(reader).isEmpty());
    assertEquals(404, failure(() -> content.read(reader, document)));
  }

  @Test
  void ancestryIsOptInAndOldClientEditsPreserveTheExplicitScope() throws Exception {
    long grandchild = department("leaf-" + term, subdepartment);
    String leaf = "leaf_" + term;
    long leafId = account(leaf, grandchild, "USER");
    save("EDITOR", true);
    assertFalse(shares.directory(owner, library).grants().getFirst().includeDescendants());
    assertTrue(content.libraries(leaf).isEmpty());
    long version = shares.directory(owner, library).version();
    String body =
        """
        {"departmentId":%d,"role":"EDITOR","canDownload":true,"includeDescendants":true,"version":%d}
        """
            .formatted(department, version);
    mvc.perform(
            put(route)
                .with(user(owner))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isOk());
    mvc.perform(get(route).with(user(owner)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.grants[0].includeDescendants").value(true));
    assertEquals("EDITOR", repository.role(library, leafId));
    assertTrue(repository.canDownload(library, leafId));
    assertEquals(document, content.read(leaf, document).id());

    save("READER", false);
    assertTrue(shares.directory(owner, library).grants().getFirst().includeDescendants());
    assertEquals("READER", repository.role(library, leafId));
    assertFalse(repository.canDownload(library, leafId));
    assertEquals(403, failure(() -> content.upload(leaf, library, "blocked.txt", bytes(term))));

    shares.save(
        owner,
        library,
        subdepartment,
        "EDITOR",
        true,
        true,
        shares.directory(owner, library).version());
    assertEquals("EDITOR", repository.role(library, leafId));
    assertEquals(1, content.libraries(leaf).size());
    content.member(owner, library, leafId, "READER", false);
    assertEquals("READER", repository.role(library, leafId));
    assertFalse(repository.canDownload(library, leafId));
    content.revoke(owner, library, leafId);
    assertEquals("EDITOR", repository.role(library, leafId));
  }

  @Test
  void liveSubtreeMoveAndScopeNarrowingCloseHistoricalLinks() throws Exception {
    shares.save(
        owner,
        library,
        department,
        "READER",
        true,
        true,
        shares.directory(owner, library).version());
    long childId = accounts.require(child).id();
    String path = "/api/documents/" + document;
    var conversation = conversations.create(child, library, "下级部门会话");
    personalSearch.favorite(child, document);
    mvc.perform(get(path + "/versions").session(session()).with(user(child)))
        .andExpect(status().isOk());
    mvc.perform(
            post(path + "/versions/1/download").session(session()).with(user(child)).with(csrf()))
        .andExpect(status().isOk())
        .andExpect(content().bytes(bytes(term)));

    var branch =
        organization.list(admin).stream()
            .filter(d -> d.id() == subdepartment)
            .findFirst()
            .orElseThrow();
    long outside = department("outside-" + term, null);
    organization.save(admin, branch.id(), branch.code(), branch.name(), outside, branch.version());
    assertTrue(content.libraries(child).isEmpty());
    assertTrue(content.search(child, term).isEmpty());
    assertTrue(personalSearch.favorites(child).isEmpty());
    assertEquals(404, failure(() -> conversations.detail(child, conversation.id())));
    mvc.perform(get(path).session(session()).with(user(child))).andExpect(status().isNotFound());
    mvc.perform(get(path + "/versions").session(session()).with(user(child)))
        .andExpect(status().isNotFound());
    mvc.perform(
            post(path + "/versions/1/download").session(session()).with(user(child)).with(csrf()))
        .andExpect(status().isNotFound());

    accounts.updateProfile(admin, childId, child, department, 0);
    assertEquals(document, content.read(child, document).id());
    accounts.updateProfile(admin, childId, child, subdepartment, 1);
    assertTrue(content.libraries(child).isEmpty());
    organization.save(
        admin, branch.id(), branch.code(), branch.name(), department, branch.version() + 1);
    assertEquals(document, content.read(child, document).id());
    assertEquals(1, personalSearch.favorites(child).size());
    shares.save(
        owner,
        library,
        department,
        "READER",
        true,
        false,
        shares.directory(owner, library).version());
    assertTrue(content.libraries(child).isEmpty());
    assertEquals(document, content.read(reader, document).id());
  }

  @Test
  void descendantGrantFencesAnUpstreamSourceThroughTheSameMembershipPredicate() {
    long childId = accounts.require(child).id();
    long source = content.createLibrary(owner, "继承来源", "");
    content.member(owner, library, childId, "READER");
    jdbc.update(
        "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        document,
        source);
    assertEquals(404, failure(() -> content.read(child, document)));
    shares.save(
        owner,
        source,
        department,
        "READER",
        false,
        true,
        shares.directory(owner, source).version());
    assertEquals(document, content.read(child, document).id());
    shares.revoke(owner, source, department, shares.directory(owner, source).version());
    assertEquals(404, failure(() -> content.read(child, document)));
    assertTrue(content.search(child, term).isEmpty());
  }
}
