package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.identity.AccountService;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.LongStream;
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
class UserGroupTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc mvc;
  @Autowired ContentService content;
  @Autowired ContentRepository repository;
  @Autowired UserGroupService groups;
  @Autowired AccountService accounts;
  @Autowired ConversationService conversations;
  @Autowired DepartmentSharingService departments;
  String admin, owner, reviewer, reader, other, child, suffix, term;
  long library, department, childDepartment, readerId, otherId, childId, document;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    suffix = UUID.randomUUID().toString().substring(0, 8);
    term = "group_policy_" + suffix;
    department = department("组部门" + suffix, null);
    childDepartment = department("组子部门" + suffix, department);
    admin = "ug_admin_" + suffix;
    owner = "ug_owner_" + suffix;
    reviewer = "ug_review_" + suffix;
    reader = "ug_reader_" + suffix;
    other = "ug_other_" + suffix;
    child = "ug_child_" + suffix;
    account(admin, "ADMIN", null);
    account(owner, "USER", null);
    long reviewerId = account(reviewer, "USER", null);
    readerId = account(reader, "USER", department);
    otherId = account(other, "USER", null);
    childId = account(child, "USER", childDepartment);
    library = content.createLibrary(owner, "用户组库" + suffix, "");
    content.member(owner, library, reviewerId, "REVIEWER");
    document = content.upload(owner, library, "用户组制度.txt", term.getBytes(StandardCharsets.UTF_8));
    content.transition(owner, document, 0, "submit");
    content.transition(reviewer, document, 1, "approve");
  }

  long account(String name, String role, Long team) {
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role,department_id) VALUES"
            + " (?,'unused',?,?,?)",
        name,
        name,
        role,
        team);
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
  }

  long department(String code, Long parent) {
    jdbc.update("INSERT INTO department(code,name,parent_id) VALUES (?,?,?)", code, code, parent);
    return jdbc.queryForObject("SELECT id FROM department WHERE code=?", Long.class, code);
  }

  UserGroupService.Spec stat(String name, boolean enabled, List<Long> members) {
    return new UserGroupService.Spec(name, "STATIC", "OR", enabled, members, List.of(), List.of());
  }

  UserGroupService.Spec dynamic(String op, List<Long> departments, List<Long> users) {
    return new UserGroupService.Spec(
        "动态" + suffix, "DYNAMIC", op, true, List.of(), departments, users);
  }

  UserGroupService.Spec spec(UserGroupService.Group group, boolean enabled, List<Long> members) {
    return stat(group.name(), enabled, members);
  }

  UserGroupService.Group create() {
    return groups.create(admin, stat("静态" + suffix, true, List.of(readerId)));
  }

  long version() {
    return jdbc.queryForObject(
        "SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
  }

  void grant(long group, String... permissions) {
    groups.saveGrant(owner, library, group, List.of(permissions), version());
  }

  MockHttpSession session() {
    var result = new MockHttpSession();
    result.setAttribute("accountVersion", 0L);
    return result;
  }

  int failure(Runnable action) {
    return assertThrows(ApiException.class, action::run).status;
  }

  @Test
  void staticGroupAllowsOnlyAdministratorToManageAndDoesNotGrantContentAutomatically() {
    var group = create();
    assertEquals(List.of(readerId), groups.read(admin, group.id()).memberIds());
    assertEquals(0, group.version());
    for (String actor : List.of(reader, owner)) {
      assertEquals(403, failure(() -> groups.create(actor, stat("越权组", true, List.of(readerId)))));
      assertEquals(403, failure(() -> groups.read(actor, group.id())));
      assertEquals(
          403,
          failure(
              () -> groups.update(actor, group.id(), 0, spec(group, false, List.of(readerId)))));
      assertEquals(
          403, failure(() -> groups.preview(actor, stat("越权预览", true, List.of(readerId)), 0)));
    }
    assertTrue(content.libraries(admin).isEmpty());
    assertTrue(content.libraries(reader).isEmpty());
    assertEquals(404, failure(() -> content.read(admin, document)));
  }

  @Test
  void versionedMetadataAndMembershipUpdatesAreAuditedAndStaleWriteCannotReplaceMembers() {
    var group = create();
    var changed = groups.update(admin, group.id(), 0, stat("改名" + suffix, true, List.of(otherId)));
    assertEquals(1, changed.version());
    assertEquals(List.of(otherId), changed.memberIds());
    assertEquals(
        409,
        failure(() -> groups.update(admin, group.id(), 0, spec(group, false, List.of(readerId)))));
    assertEquals(List.of(otherId), groups.read(admin, group.id()).memberIds());
    assertEquals(
        2L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE resource_type='USER_GROUP' AND resource_id=?",
            Long.class,
            String.valueOf(group.id())));
  }

  @Test
  void staticGrantCoversReadSearchAndDownloadAndNeverAddsHighPrivileges() throws Exception {
    var group = create();
    grant(group.id(), "READ", "EDIT", "DOWNLOAD");
    assertEquals(
        Set.of("READ", "EDIT", "DOWNLOAD"),
        new HashSet<>(repository.permissions(library, readerId)));
    assertEquals(document, content.read(reader, document).id());
    assertEquals(1, content.libraries(reader).size());
    mvc.perform(
            get("/api/search/fulltext")
                .with(user(reader))
                .session(session())
                .param("q", term)
                .param("mode", "exact")
                .param("libraryId", Long.toString(library)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].id").value(document));
    mvc.perform(
            post("/api/documents/" + document + "/download")
                .with(user(reader))
                .session(session())
                .with(csrf()))
        .andExpect(status().isOk());
    long draft =
        content.upload(
            reader, library, "组编辑草稿.txt", ("新正文" + suffix).getBytes(StandardCharsets.UTF_8));
    content.transition(reader, draft, 0, "submit");
    assertEquals(403, failure(() -> content.transition(reader, draft, 1, "approve")));
    assertEquals(403, failure(() -> content.transition(reader, draft, 1, "publish")));
    assertTrue(content.libraries(admin).isEmpty());
  }

  @Test
  void staticRemovalAndDisableRecheckOldReadSearchDownloadAndConversations() throws Exception {
    var group = create();
    grant(group.id(), "READ", "DOWNLOAD");
    var conversation = conversations.create(reader, library, "组授权会话");
    groups.update(admin, group.id(), 0, spec(group, true, List.of()));
    assertEquals(404, failure(() -> content.read(reader, document)));
    assertEquals(404, failure(() -> conversations.detail(reader, conversation.id())));
    mvc.perform(
            get("/api/search/fulltext")
                .with(user(reader))
                .session(session())
                .param("q", term)
                .param("libraryId", Long.toString(library)))
        .andExpect(status().isNotFound());
    mvc.perform(
            post("/api/documents/" + document + "/download")
                .with(user(reader))
                .session(session())
                .with(csrf()))
        .andExpect(status().isNotFound());
    var restored = groups.update(admin, group.id(), 1, spec(group, true, List.of(readerId)));
    assertEquals(document, content.read(reader, document).id());
    groups.update(admin, group.id(), restored.version(), spec(group, false, List.of(readerId)));
    assertEquals(404, failure(() -> content.read(reader, document)));
    assertTrue(groups.grants(owner, library).grants().stream().anyMatch(g -> !g.enabled()));
  }

  @Test
  void dynamicDepartmentIsExactAndReassignmentAppliesWithoutCopyingIndividualRows() {
    var group = groups.create(admin, dynamic("OR", List.of(department), List.of()));
    grant(group.id(), "READ");
    assertEquals(document, content.read(reader, document).id());
    assertEquals(404, failure(() -> content.read(child, document)));
    accounts.updateProfile(admin, readerId, reader, childDepartment, 0);
    assertEquals(404, failure(() -> content.read(reader, document)));
    accounts.updateProfile(admin, readerId, reader, department, 1);
    assertEquals(document, content.read(reader, document).id());
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM library_member WHERE library_id=? AND user_id=?",
            Long.class,
            library,
            readerId));
  }

  @Test
  void dynamicPreviewAndRuntimeAgreeForAndOrAndSingleCriterion() {
    var both = dynamic("AND", List.of(department), List.of(readerId, otherId));
    assertEquals(
        List.of(readerId),
        groups.preview(admin, both, 0).items().stream()
            .map(UserGroupService.Candidate::id)
            .toList());
    var group = groups.create(admin, both);
    grant(group.id(), "READ");
    assertEquals(document, content.read(reader, document).id());
    assertEquals(404, failure(() -> content.read(other, document)));
    var any = dynamic("OR", List.of(department), List.of(readerId, otherId));
    groups.update(admin, group.id(), 0, any);
    assertEquals(
        Set.of(readerId, otherId),
        new HashSet<>(
            groups.preview(admin, any, 0).items().stream()
                .map(UserGroupService.Candidate::id)
                .toList()));
    assertEquals(document, content.read(other, document).id());
    var only = dynamic("AND", List.of(department), List.of());
    assertEquals(1, groups.preview(admin, only, 0).total());
    groups.update(admin, group.id(), 1, only);
    assertEquals(404, failure(() -> content.read(other, document)));
  }

  @Test
  void inactiveAndForcedPasswordAccountsDoNotMatchAndCannotBeNewlyAdded() {
    var group = create();
    grant(group.id(), "READ");
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE id=?", readerId);
    assertTrue(repository.libraries(readerId).isEmpty());
    assertTrue(groups.candidates(admin, reader, Long.MAX_VALUE).items().isEmpty());
    assertEquals(
        400, failure(() -> groups.create(admin, stat("不合格成员" + suffix, true, List.of(readerId)))));
    var disabled = groups.update(admin, group.id(), 0, spec(group, false, List.of(readerId)));
    assertFalse(disabled.enabled());
    assertEquals(0, groups.preview(admin, spec(group, false, List.of(readerId)), 0).total());
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE id=?", readerId);
    assertTrue(repository.libraries(readerId).isEmpty());
  }

  @Test
  void directGrantOverridesGroupsWhileOtherIndirectGroupsMergeWithoutDuplicates() {
    var group = create();
    grant(group.id(), "READ", "EDIT");
    var second = groups.create(admin, stat("下载组" + suffix, true, List.of(readerId)));
    grant(second.id(), "READ", "DOWNLOAD");
    assertEquals(
        Set.of("READ", "EDIT", "DOWNLOAD"),
        new HashSet<>(repository.permissions(library, readerId)));
    assertEquals(1, content.libraries(reader).size());
    content.member(owner, library, readerId, "READER", false);
    assertEquals(List.of("READ"), repository.permissions(library, readerId));
    assertFalse(repository.canDownload(library, readerId));
    content.revoke(owner, library, readerId);
    assertTrue(repository.has(library, readerId, "EDIT"));
    assertTrue(repository.canDownload(library, readerId));
  }

  @Test
  void groupAndDepartmentSourcesMergeButKeepNoReviewPublishOrManage() {
    var group = create();
    grant(group.id(), "READ", "DOWNLOAD");
    departments.save(owner, library, department, "EDITOR", false, version());
    assertEquals(
        Set.of("READ", "EDIT", "DOWNLOAD"),
        new HashSet<>(repository.permissions(library, readerId)));
    assertEquals(1, content.libraries(reader).size());
    groups.revokeGrant(owner, library, group.id(), version());
    assertEquals(Set.of("READ", "EDIT"), new HashSet<>(repository.permissions(library, readerId)));
    assertFalse(repository.canDownload(library, readerId));
  }

  @Test
  void libraryManagerCannotEditEnterpriseGroupsAndReaderCannotManageGrantDirectory() {
    var group = create();
    grant(group.id(), "READ");
    assertEquals(
        403,
        failure(() -> groups.update(owner, group.id(), 0, spec(group, false, List.of(readerId)))));
    assertEquals(403, failure(() -> groups.grants(reader, library)));
    assertEquals(
        403,
        failure(
            () ->
                groups.saveGrant(reader, library, group.id(), List.of("READ", "EDIT"), version())));
    assertEquals(403, failure(() -> groups.grantCandidates(reader, library, "", Long.MAX_VALUE)));
    assertEquals(1, groups.grants(admin, library).grants().size());
    assertTrue(content.libraries(admin).isEmpty());
  }

  @Test
  void groupSharingStillRespectsDocumentAclAndSourceRules() {
    var group = create();
    grant(group.id(), "READ");
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    assertEquals(404, failure(() -> content.read(reader, document)));
    jdbc.update("INSERT INTO document_acl(document_id,user_id) VALUES (?,?)", document, readerId);
    assertEquals(document, content.read(reader, document).id());
    long source = content.createLibrary(owner, "另一个来源库" + suffix, "");
    jdbc.update(
        "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        document,
        source);
    assertEquals(404, failure(() -> content.read(reader, document)));
    groups.saveGrant(owner, source, group.id(), List.of("READ"), 0);
    assertEquals(document, content.read(reader, document).id());
  }

  @Test
  void disabledGroupCannotBeNewlyGrantedAndGrantVersionAndAllowedPermissionsAreEnforced() {
    var group = create();
    long before = version();
    grant(group.id(), "READ");
    assertEquals(
        409, failure(() -> groups.saveGrant(owner, library, group.id(), List.of("READ"), before)));
    for (var permissions :
        List.of(
            List.of("EDIT"),
            List.of("READ", "REVIEW"),
            List.of("READ", "PUBLISH"),
            List.of("READ", "MANAGE"),
            List.of("READ", "READ")))
      assertEquals(
          400, failure(() -> groups.saveGrant(owner, library, group.id(), permissions, version())));
    groups.update(admin, group.id(), 0, spec(group, false, List.of(readerId)));
    assertEquals(
        409,
        failure(() -> groups.saveGrant(owner, library, group.id(), List.of("READ"), version())));
    assertTrue(
        groups.grantCandidates(owner, library, "静态" + suffix, Long.MAX_VALUE).items().isEmpty());
    groups.revokeGrant(owner, library, group.id(), version());
    assertTrue(groups.grants(owner, library).grants().isEmpty());
  }

  @Test
  void archivedLibraryRetainsReadButBlocksEditingAndGroupGrantChanges() {
    var group = create();
    grant(group.id(), "READ", "EDIT", "DOWNLOAD");
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertEquals(document, content.read(reader, document).id());
    assertFalse(groups.grants(owner, library).writable());
    assertEquals(409, failure(() -> groups.revokeGrant(owner, library, group.id(), version())));
    assertEquals(
        409,
        failure(() -> groups.saveGrant(owner, library, group.id(), List.of("READ"), version())));
    assertEquals(
        409, failure(() -> content.upload(reader, library, "归档写入.txt", new byte[] {1, 2, 3})));
  }

  @Test
  void boundsRejectDuplicateUnknownAndAmbiguousRules() {
    assertEquals(
        400, failure(() -> groups.create(admin, stat("重复成员", true, List.of(readerId, readerId)))));
    assertEquals(
        400,
        failure(
            () ->
                groups.create(
                    admin, stat("超量成员", true, LongStream.rangeClosed(1, 501).boxed().toList()))));
    assertEquals(400, failure(() -> groups.create(admin, dynamic("AND", List.of(), List.of()))));
    assertEquals(
        400,
        failure(() -> groups.create(admin, dynamic("OR", List.of(Long.MAX_VALUE), List.of()))));
    assertEquals(
        400,
        failure(
            () ->
                groups.create(
                    admin,
                    dynamic("OR", LongStream.rangeClosed(1, 21).boxed().toList(), List.of()))));
    assertEquals(
        400,
        failure(
            () ->
                groups.create(
                    admin,
                    new UserGroupService.Spec(
                        "静态混规则",
                        "STATIC",
                        "AND",
                        true,
                        List.of(),
                        List.of(department),
                        List.of()))));
    assertEquals(400, failure(() -> groups.list(admin, "", 0)));
    assertEquals(400, failure(() -> groups.preview(admin, stat("预览", true, List.of()), -1)));
  }

  @Test
  void emptyStaticGroupAndDisabledRulePreviewAreSafeAndBounded() {
    var empty = groups.create(admin, stat("空组" + suffix, true, List.of()));
    grant(empty.id(), "READ");
    assertTrue(content.libraries(reader).isEmpty());
    assertEquals(0, groups.preview(admin, stat("空组预览", true, List.of()), 0).total());
    var disabled = stat("停用组预览", false, List.of(readerId));
    assertEquals(1, groups.preview(admin, disabled, 0).total());
    assertTrue(content.libraries(reader).isEmpty());
  }

  @Test
  void groupListAndCandidateCursorAreBoundedAndStable() {
    for (int i = 0; i < 21; i++)
      groups.create(admin, stat("分页组" + suffix + "-" + i, true, List.of()));
    var first = groups.list(admin, suffix, Long.MAX_VALUE);
    assertEquals(20, first.items().size());
    assertNotNull(first.nextBefore());
    var second = groups.list(admin, suffix, first.nextBefore());
    assertEquals(1, second.items().size());
    assertNull(second.nextBefore());
    assertTrue(first.items().stream().noneMatch(g -> g.id() == second.items().getFirst().id()));
    for (int i = 0; i < 31; i++) account("ug_page_" + suffix + "_" + i, "USER", null);
    var people = groups.candidates(admin, "ug_page_" + suffix, Long.MAX_VALUE);
    assertEquals(30, people.items().size());
    assertNotNull(people.nextBefore());
    assertEquals(
        1, groups.candidates(admin, "ug_page_" + suffix, people.nextBefore()).items().size());
  }

  @Test
  void rulePreviewCountsAllMatchesButReturnsStableTwentyItemPages() {
    var ids = new ArrayList<Long>();
    for (int i = 0; i < 25; i++) ids.add(account("ug_preview_" + suffix + "_" + i, "USER", null));
    var spec = stat("预览分页" + suffix, true, ids);
    var first = groups.preview(admin, spec, 0);
    assertEquals(25, first.total());
    assertEquals(20, first.items().size());
    assertNotNull(first.nextAfter());
    var second = groups.preview(admin, spec, first.nextAfter());
    assertEquals(25, second.total());
    assertEquals(5, second.items().size());
    assertNull(second.nextAfter());
    assertTrue(
        first.items().stream()
            .noneMatch(a -> second.items().stream().anyMatch(b -> a.id() == b.id())));
  }

  @Test
  void grantLimitIsFiftyAndNoAdditionalPrivilegeCanBeSmuggledViaJson() throws Exception {
    for (int i = 0; i < 50; i++) {
      var g = groups.create(admin, stat("授权上限" + suffix + "-" + i, true, List.of()));
      grant(g.id(), "READ");
    }
    var extra = create();
    assertEquals(409, failure(() -> grant(extra.id(), "READ")));
    assertEquals(50, groups.grants(owner, library).grants().size());
    mvc.perform(
            put("/api/libraries/" + library + "/group-grants")
                .with(user(owner))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(
                    "{\"groupId\":"
                        + extra.id()
                        + ",\"permissions\":[\"READ\",\"MANAGE\"],\"version\":"
                        + version()
                        + "}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void directPersonalGrantAlsoRejectsDisabledAndForcedPasswordAccountsInRepository() {
    content.member(owner, library, readerId, "READER");
    repository.requireReadable(document, readerId);
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE id=?", readerId);
    assertEquals(404, failure(() -> repository.requireReadable(document, readerId)));
    assertTrue(repository.libraries(readerId).isEmpty());
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE id=?", readerId);
    assertEquals(404, failure(() -> repository.requireReadable(document, readerId)));
    assertTrue(repository.libraries(readerId).isEmpty());
    jdbc.update("UPDATE app_user SET enabled=TRUE WHERE id=?", readerId);
    repository.requireReadable(document, readerId);
  }

  @Test
  void httpRequiresAdminAndCsrfAndExplicitVersions() throws Exception {
    var group = create();
    String route = "/api/admin/user-groups";
    mvc.perform(get(route).with(user(owner)).session(session())).andExpect(status().isForbidden());
    mvc.perform(
            post(route)
                .with(user(admin))
                .session(session())
                .contentType("application/json")
                .content(
                    "{\"name\":\"HTTP组\",\"type\":\"STATIC\",\"operator\":\"OR\",\"enabled\":true,\"memberIds\":[],\"departmentIds\":[],\"accountIds\":[]}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            put(route + "/" + group.id())
                .with(user(admin))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(
                    "{\"name\":\"HTTP组\",\"type\":\"STATIC\",\"operator\":\"OR\",\"enabled\":true,\"memberIds\":[],\"departmentIds\":[],\"accountIds\":[]}"))
        .andExpect(status().isBadRequest());
    mvc.perform(get(route).with(user(admin)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].id").value(group.id()))
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
  }
}
