package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.integration.*;
import cn.zhixu.knowledge.search.FulltextSearchService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@Transactional
class LibraryPermissionsTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ContentRepository repository;
  @Autowired LibraryPermissionService permissions;
  @Autowired GovernanceService governance;
  @Autowired RevisionService revisions;
  @Autowired ReviewQueue review;
  @Autowired ApiCredentialService credentials;
  @Autowired OpenKnowledgeWriteService writes;
  @Autowired FulltextSearchService search;
  String owner, author, reviewer, admin;
  long library, document;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      var url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    var suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "perm_owner_" + suffix;
    author = "perm_author_" + suffix;
    reviewer = "perm_review_" + suffix;
    admin = "perm_admin_" + suffix;
    for (String name : List.of(owner, author, reviewer, admin))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          name,
          name,
          name.equals(admin) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "权限测试", "");
    content.member(owner, library, uid(author), "EDITOR");
    content.member(owner, library, uid(reviewer), "REVIEWER");
    document = content.upload(author, library, "资料.txt", bytes("权限全文检索稀有词"));
  }

  long uid(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  long lv() {
    return jdbc.queryForObject(
        "SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
  }

  long dv() {
    return repository.metadata(document).version();
  }

  int failure(Runnable f) {
    return assertThrows(ApiException.class, f::run).status;
  }

  void grant(String actor, String... rights) {
    permissions.member(owner, library, uid(actor), List.of(rights));
  }

  void direct() {
    permissions.mode(owner, library, "DIRECT_PUBLISH", lv());
  }

  void publish() {
    content.transition(author, document, dv(), "submit");
    content.transition(reviewer, document, dv(), "approve");
  }

  @Test
  void legacyRolesAndDefaultModeRemainCompatible() {
    var members = content.members(owner, library);
    assertEquals(
        List.of("READ", "EDIT"),
        members.stream()
            .filter(m -> m.userId() == uid(author))
            .findFirst()
            .orElseThrow()
            .permissions());
    assertEquals(
        List.of("READ", "EDIT", "REVIEW"),
        members.stream()
            .filter(m -> m.userId() == uid(reviewer))
            .findFirst()
            .orElseThrow()
            .permissions());
    assertEquals("INDEPENDENT_REVIEW", content.libraries(author).getFirst().publishMode());
    assertFalse(repository.has(library, uid(author), "PUBLISH"));
    assertEquals(403, failure(() -> content.transition(author, document, dv(), "publish")));
  }

  @Test
  void independentReviewStillForbidsSelfApprovalEvenWithAllCapabilities() {
    grant(author, "READ", "EDIT", "REVIEW", "PUBLISH", "MANAGE");
    content.transition(author, document, dv(), "submit");
    assertEquals(403, failure(() -> content.transition(author, document, dv(), "approve")));
    assertEquals(403, failure(() -> content.transition(author, document, dv(), "publish")));
    assertEquals("PENDING", repository.metadata(document).status());
  }

  @Test
  void reviewOnlyMemberCanApproveButCannotEdit() {
    grant(reviewer, "READ", "REVIEW");
    assertEquals(403, failure(() -> content.upload(reviewer, library, "越权.txt", bytes("越权"))));
    content.transition(author, document, dv(), "submit");
    assertTrue(
        review.list(reviewer, "incoming", Long.MAX_VALUE).items().stream()
            .anyMatch(e -> e.documentId() == document && e.changeVersion() == dv()));
    assertTrue(review.guidance(author, document, 0).reviewers().contains(reviewer));
    content.transition(reviewer, document, dv(), "approve");
    assertEquals("PUBLISHED", repository.metadata(document).status());
    assertEquals(
        403, failure(() -> revisions.create(reviewer, document, dv(), "越权.txt", bytes("越权"), "")));
  }

  @Test
  void editAndReviewCombineWithoutGrantingPublishOrManage() {
    grant(author, "READ", "EDIT", "REVIEW");
    assertEquals(
        Set.of("READ", "EDIT", "REVIEW"), Set.copyOf(repository.permissions(library, uid(author))));
    assertEquals(403, failure(() -> permissions.mode(author, library, "DIRECT_PUBLISH", lv())));
    assertEquals(
        403,
        failure(
            () -> permissions.member(author, library, uid(reviewer), List.of("READ", "MANAGE"))));
  }

  @Test
  void explicitDirectPublishCapturesVersionIndexAndAudit() {
    grant(author, "READ", "EDIT", "PUBLISH");
    direct();
    content.transition(author, document, dv(), "publish");
    assertEquals("PUBLISHED", repository.metadata(document).status());
    assertEquals("PUBLISHED", revisions.list(author, document).getFirst().state());
    assertTrue(
        search.search(author, "权限全文检索稀有词", null, null, null, 1, 20, "exact").items().stream()
            .anyMatch(d -> d.id() == document));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='DOCUMENT_PUBLISH'",
            Long.class,
            author));
  }

  @Test
  void directPublishRequiresEditPermissionAndCurrentVersion() {
    grant(author, "READ", "PUBLISH");
    direct();
    assertEquals(403, failure(() -> content.transition(author, document, dv(), "publish")));
    grant(author, "READ", "EDIT", "PUBLISH");
    assertEquals(409, failure(() -> content.transition(author, document, dv() + 1, "publish")));
    assertEquals("DRAFT", repository.metadata(document).status());
  }

  @Test
  void directPublishCannotPublishOthersDraftAndRequiresReady() {
    grant(reviewer, "READ", "EDIT", "REVIEW", "PUBLISH");
    grant(author, "READ", "EDIT", "PUBLISH");
    direct();
    assertEquals(403, failure(() -> content.transition(reviewer, document, dv(), "publish")));
    jdbc.update("UPDATE knowledge_document SET parse_state='QUEUED' WHERE id=?", document);
    assertEquals(409, failure(() -> content.transition(author, document, dv(), "publish")));
  }

  @Test
  void directPublishPreservesRestrictedDocumentBoundary() {
    grant(author, "READ", "EDIT", "PUBLISH");
    direct();
    governance.access(owner, document, true, List.of(uid(owner)), dv());
    assertEquals(404, failure(() -> content.transition(author, document, dv(), "publish")));
    assertEquals("DRAFT", repository.metadata(document).status());
  }

  @Test
  void revokedProvenanceBlocksDirectPublish() {
    grant(author, "READ", "EDIT", "PUBLISH");
    direct();
    long sourceLibrary = content.createLibrary(owner, "来源", "");
    jdbc.update(
        "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        document,
        sourceLibrary);
    assertEquals(404, failure(() -> content.transition(author, document, dv(), "publish")));
  }

  @Test
  void archivedLibraryCannotDirectPublish() {
    grant(author, "READ", "EDIT", "PUBLISH");
    direct();
    governance.lifecycle(owner, library, "archive", lv());
    assertEquals(409, failure(() -> content.transition(author, document, dv(), "publish")));
  }

  @Test
  void superAdministratorManagesAndExplicitlyGrantsScopedAccess() {
    assertTrue(content.libraries(admin).isEmpty());
    assertEquals(
        List.of("MANAGE"),
        permissions.manageable(admin).stream()
            .filter(l -> l.id() == library)
            .findFirst()
            .orElseThrow()
            .permissions());
    assertEquals(404, failure(() -> content.read(admin, document)));
    permissions.member(admin, library, uid(admin), List.of("READ", "REVIEW"));
    assertEquals(document, content.read(admin, document).id());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND"
                + " action='MEMBER_PERMISSIONS_UPDATED'",
            Long.class,
            admin));
    governance.access(owner, document, true, List.of(uid(author)), dv());
    assertEquals(404, failure(() -> content.read(admin, document)));
  }

  @Test
  void superAdministratorCanTransferOwnerWithoutContentGrant() {
    governance.transferOwner(admin, library, uid(author), lv());
    assertEquals(
        uid(author),
        jdbc.queryForObject(
            "SELECT owner_id FROM knowledge_library WHERE id=?", Long.class, library));
    assertEquals("EDITOR", repository.role(library, uid(owner)));
    assertFalse(repository.has(library, uid(owner), "PUBLISH"));
    assertFalse(repository.has(library, uid(owner), "MANAGE"));
    assertTrue(content.libraries(admin).isEmpty());
  }

  @Test
  void scopedManagerConfiguresWithoutEditAndCanBeRevoked() {
    grant(reviewer, "READ", "MANAGE");
    permissions.mode(reviewer, library, "DIRECT_PUBLISH", lv());
    assertEquals(403, failure(() -> content.upload(reviewer, library, "禁止编辑.txt", bytes("新资料"))));
    content.revoke(owner, library, uid(reviewer));
    assertEquals(
        403, failure(() -> permissions.mode(reviewer, library, "INDEPENDENT_REVIEW", lv())));
  }

  @Test
  void policyVersionAndOwnerInvariantsAreChecked() {
    assertEquals(409, failure(() -> permissions.mode(owner, library, "DIRECT_PUBLISH", lv() + 1)));
    assertEquals(
        400, failure(() -> permissions.member(owner, library, uid(owner), List.of("READ"))));
    assertEquals(
        400, failure(() -> permissions.member(owner, library, uid(author), List.of("EDIT"))));
    assertEquals(
        400,
        failure(() -> permissions.member(owner, library, uid(author), List.of("READ", "READ"))));
  }

  @Test
  void departmentGrantRetainsOriginalScopeAndDirectMembershipOverridesIt() {
    jdbc.update("INSERT INTO department(code,name) VALUES (?,?)", owner, owner);
    long department =
        jdbc.queryForObject("SELECT id FROM department WHERE code=?", Long.class, owner);
    jdbc.update("UPDATE app_user SET department_id=? WHERE username=?", department, reviewer);
    jdbc.update(
        "INSERT INTO library_department_grant(library_id,department_id,member_role,can_download)"
            + " VALUES (?,?,'EDITOR',TRUE)",
        library,
        department);
    content.revoke(owner, library, uid(reviewer));
    assertEquals(
        List.of("READ", "EDIT", "DOWNLOAD"), repository.permissions(library, uid(reviewer)));
    grant(reviewer, "READ", "REVIEW");
    assertEquals(List.of("READ", "REVIEW"), repository.permissions(library, uid(reviewer)));
  }

  @Test
  void directRevisionAndReviewOnlyReviewerUseSamePolicy() {
    publish();
    grant(reviewer, "READ", "REVIEW");
    grant(author, "READ", "EDIT", "PUBLISH");
    direct();
    long number = revisions.create(author, document, dv(), "修订.txt", bytes("修订资料内容"), "修改");
    revisions.transition(author, document, number, 0, "publish");
    assertEquals(number, repository.metadata(document).contentRevision());
    number = revisions.create(author, document, dv(), "再修订.txt", bytes("再次修订"), "修改");
    revisions.transition(author, document, number, 0, "submit");
    revisions.transition(reviewer, document, number, 1, "approve");
    assertEquals(number, repository.metadata(document).contentRevision());
  }

  @Test
  void existingApiScopeCannotDirectPublishAndNewScopeStillRequiresAccountPermission() {
    grant(author, "READ", "EDIT", "PUBLISH");
    direct();
    var issued =
        credentials.create(
            author,
            new ApiCredentialService.Settings(
                "旧写接口",
                Set.of("DOCUMENT_SUBMIT"),
                Set.of(library),
                Instant.now().plusSeconds(3600)));
    var principal = credentials.authenticate(issued.secret());
    assertEquals(
        403,
        failure(
            () ->
                writes.transition(
                    principal, library, document, "direct-publish-test", dv(), "publish")));
    var added =
        credentials.create(
            author,
            new ApiCredentialService.Settings(
                "发布接口",
                Set.of("DOCUMENT_PUBLISH"),
                Set.of(library),
                Instant.now().plusSeconds(3600)));
    var publishing = credentials.authenticate(added.secret());
    writes.transition(publishing, library, document, "direct-publish-new", dv(), "publish");
    assertEquals("PUBLISHED", repository.metadata(document).status());
  }

  @Test
  void managerCanCancelOthersRevisionAndPlanRetentionWithoutEdit() {
    publish();
    long revision = revisions.create(author, document, dv(), "修订.md", bytes("尚未完成的修订"), "");
    grant(reviewer, "READ", "MANAGE");
    assertTrue(revisions.list(reviewer, document).stream().anyMatch(r -> r.number() == revision));
    revisions.transition(reviewer, document, revision, 0, "cancel");
    assertEquals("CANCELLED", revisions.list(reviewer, document).getFirst().state());
    assertNotNull(revisions.retention(reviewer, document, 3));
    assertFalse(repository.has(library, uid(reviewer), "EDIT"));
  }

  @Test
  void apiReviewOnlyMemberCanApproveWithoutReceivingEditPermission() {
    content.transition(author, document, dv(), "submit");
    grant(reviewer, "READ", "REVIEW");
    var issued =
        credentials.create(
            reviewer,
            new ApiCredentialService.Settings(
                "纯审核",
                Set.of("DOCUMENT_REVIEW"),
                Set.of(library),
                Instant.now().plusSeconds(3600)));
    var principal = credentials.authenticate(issued.secret());
    writes.transition(principal, library, document, "review-without-edit", dv(), "approve");
    assertEquals("PUBLISHED", repository.metadata(document).status());
    assertFalse(repository.has(library, uid(reviewer), "EDIT"));
  }

  @Test
  void directPublishReplayRechecksCurrentAccountGrant() {
    grant(author, "READ", "EDIT", "PUBLISH");
    direct();
    var issued =
        credentials.create(
            author,
            new ApiCredentialService.Settings(
                "发布",
                Set.of("DOCUMENT_PUBLISH"),
                Set.of(library),
                Instant.now().plusSeconds(3600)));
    var principal = credentials.authenticate(issued.secret());
    long version = dv();
    writes.transition(principal, library, document, "repeat-direct-publish", version, "publish");
    grant(author, "READ", "EDIT");
    assertEquals(
        403,
        failure(
            () ->
                writes.transition(
                    principal, library, document, "repeat-direct-publish", version, "publish")));
  }
}
