package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.identity.OffboardingService;
import cn.zhixu.knowledge.search.FulltextSearchService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Transactional
class PersonalLibraryTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ContentRepository repository;
  @Autowired GovernanceService governance;
  @Autowired LibraryPermissionService permissions;
  @Autowired DepartmentSharingService departments;
  @Autowired UserGroupService groups;
  @Autowired LibraryAccessRequestService requests;
  @Autowired DocumentShareService shares;
  @Autowired OffboardingService offboarding;
  @Autowired ConversationService conversations;
  @Autowired FulltextSearchService search;
  @Autowired MockMvc mvc;

  String owner = "personal_library_owner";
  String colleague = "personal_library_colleague";
  String admin = "personal_library_administrator";
  static final String KEYWORD = "PersonalLibraryMarker327";

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      var url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    for (String name : List.of(owner, colleague, admin))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role)"
              + " VALUES (?,'unused',?,?)",
          name,
          name,
          name.equals(admin) ? "ADMIN" : "USER");
  }

  long id(String name) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
  }

  long personal() {
    return content.createLibrary(owner, "个人验收库", "", "PERSONAL", null, null);
  }

  long draft(long library) {
    return content.upload(
        owner, library, "验收.txt", ("合成验收 " + KEYWORD).getBytes(StandardCharsets.UTF_8));
  }

  void assertFailure(int status, Runnable action) {
    assertEquals(status, assertThrows(ApiException.class, action::run).status);
  }

  MockHttpSession session() {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    return session;
  }

  @Test
  void browserContractExposesPersonalCreateAndScopesToActor() throws Exception {
    mvc.perform(get("/api/libraries/creation-options"))
        .andExpect(status().isUnauthorized());
    mvc.perform(get("/api/libraries/creation-options").with(user(owner)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.types[0].libraryType").value("PERSONAL"))
        .andExpect(jsonPath("$.types[0].visibilities[0]").value("OWNER_ONLY"));
    mvc.perform(
            post("/api/libraries")
                .with(user(owner))
                .session(session())
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"实测个人库","description":"","libraryType":"PERSONAL",
                     "visibility":"OWNER_ONLY"}
                    """))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").isNumber());
    mvc.perform(get("/api/libraries").with(user(owner)).session(session()))
        .andExpect(jsonPath("$[0].ownerId").value(id(owner)))
        .andExpect(jsonPath("$[0].libraryType").value("PERSONAL"))
        .andExpect(jsonPath("$[0].visibility").value("OWNER_ONLY"))
        .andExpect(jsonPath("$[0].publishMode").value("DIRECT_PUBLISH"));
    mvc.perform(get("/api/libraries").with(user(colleague)).session(session()))
        .andExpect(content().json("[]"));
  }

  @Test
  void validatesNamesAndTypesBeforeAnyWrite() {
    assertFailure(400, () -> content.createLibrary(owner, "库", "", "OTHER", null, null));
    assertFailure(
        400, () -> content.createLibrary(owner, "库", "", "PERSONAL", null, "ENTERPRISE_MEMBERS"));
    assertFailure(400, () -> content.createLibrary(owner, "库", "", "PERSONAL", 1L, null));
    for (String type : List.of("DEPARTMENT", "ENTERPRISE"))
      assertFailure(403, () -> content.createLibrary(owner, "库", "", type, null, null));
    assertFailure(
        400, () -> content.createLibrary(owner, "库".repeat(101), "", "PERSONAL", null, null));
    assertTrue(content.libraries(owner).isEmpty());
    var library = content.createLibrary(owner, "库".repeat(100), "", "PERSONAL", null, null);
    assertEquals(library, content.libraries(owner).getFirst().id());
    assertEquals(100, content.libraries(owner).getFirst().name().length());
  }

  @Test
  void supplementaryCharactersRoundTripWithoutTruncation() {
    String name = "资料".repeat(49) + "📄📚";
    long library = content.createLibrary(owner, name, "", "PERSONAL", null, null);
    var created = content.libraries(owner).getFirst();
    assertEquals(name, created.name());
    assertEquals(100, created.name().codePointCount(0, created.name().length()));
    assertFailure(
        400, () -> content.createLibrary(owner, name + "末", "", "PERSONAL", null, null));
    assertFailure(400, () ->
        governance.settings(owner, library, name + "末", "", created.quotaBytes(), created.version()));
    assertEquals(List.of(created), content.libraries(owner));

    String renamed = "📄".repeat(100);
    governance.settings(owner, library, renamed, "", created.quotaBytes(), created.version());
    assertEquals(renamed, content.libraries(owner).getFirst().name());
  }

  @Test
  void omittedTypeRetainsLegacyMembershipAndIndependentReview() {
    long library = content.createLibrary(owner, "兼容库", "");
    content.member(owner, library, id(colleague), "READER");
    var visible = content.libraries(colleague).getFirst();
    assertEquals(library, visible.id());
    assertEquals("LEGACY", visible.libraryType());
    assertEquals("EXPLICIT_MEMBERS", visible.visibility());
    assertEquals("INDEPENDENT_REVIEW", visible.publishMode());
    assertTrue(repository.canManage(library, id(admin)));
  }

  @Test
  void personalPublishOnlyEntersOwnersSearchAndAnswerScope() {
    long library = personal();
    long document = draft(library);
    assertFailure(409, () -> content.transition(owner, document, 0, "submit"));
    assertEquals("DRAFT", repository.metadata(document).status());
    content.transition(owner, document, 0, "publish");
    assertEquals("PUBLISHED", repository.metadata(document).status());
    assertTrue(content.read(owner, document).content().contains(KEYWORD));
    assertEquals(1, search.search(owner, KEYWORD, null, null, null, 1, 20, "exact").total());
    assertEquals(library, conversations.create(owner, library, "本人资料").libraryId());
    for (String actor : List.of(colleague, admin)) {
      assertFailure(404, () -> content.documents(actor, library));
      assertFailure(404, () -> content.read(actor, document));
      assertEquals(0, search.search(actor, KEYWORD, null, null, null, 1, 20, "exact").total());
      assertFailure(404, () -> conversations.create(actor, library, "范围检查"));
    }
  }

  @Test
  void ordinaryAndComposableGrantsCannotChangePersonalScope() {
    long library = personal();
    assertFailure(403, () -> content.member(owner, library, id(colleague), "READER"));
    assertFailure(403, () -> permissions.member(owner, library, id(colleague), List.of("READ")));
    assertFailure(403, () -> departments.save(owner, library, 1, "READER", false, 0));
    assertFailure(403, () -> groups.saveGrant(owner, library, 1, List.of("READ"), 0));
    assertFailure(403, () -> requests.rotate(owner, library, 0));
    assertFailure(403, () -> governance.transferOwner(owner, library, id(colleague), 0));
    assertFailure(409, () -> permissions.mode(owner, library, "INDEPENDENT_REVIEW", 0));
    assertEquals(1, content.members(owner, library).size());
    assertEquals(0, content.libraries(owner).getFirst().version());
    long document = draft(library);
    content.transition(owner, document, 0, "publish");
    assertFailure(403, () -> shares.create(owner, document, colleague, 20));
  }

  @Test
  void staleMembershipDoesNotGiveReadOrManageAccess() throws Exception {
    long library = personal();
    long document = draft(library);
    content.transition(owner, document, 0, "publish");
    jdbc.update(
        "INSERT INTO library_member(library_id,user_id,member_role,can_manage,can_download)"
            + " VALUES (?,?,'READER',TRUE,TRUE)",
        library,
        id(colleague));
    assertTrue(content.libraries(colleague).isEmpty());
    assertFailure(404, () -> content.read(colleague, document));
    assertFalse(repository.canManage(library, id(colleague)));
    assertFalse(repository.canDownload(library, id(colleague)));
    mvc.perform(
            post("/api/documents/{id}/download", document)
                .with(user(colleague))
                .session(session())
                .with(csrf()))
        .andExpect(status().isNotFound());
  }

  @Test
  void administrativeDirectoryAndOffboardingExcludeAnotherUsersPrivateLibrary() {
    long library = personal();
    assertFalse(repository.canManage(library, id(admin)));
    assertTrue(repository.manageable(id(admin)).stream().noneMatch(row -> row.id() == library));
    assertFailure(404, () -> content.members(admin, library));
    assertFailure(404, () -> governance.transferOwner(admin, library, id(colleague), 0));
    assertEquals(0, offboarding.snapshot(admin, id(owner), id(colleague)).ownedTotal());
    governance.lifecycle(owner, library, "delete", 0);
    assertTrue(governance.recycledLibraries(admin).stream().noneMatch(row -> row.id() == library));
    assertTrue(governance.recycledLibraries(owner).stream().anyMatch(row -> row.id() == library));
  }
}
