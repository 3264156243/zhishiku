package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class DocumentEditLeaseTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ContentRepository repository;
  @Autowired RevisionService revisions;
  @Autowired GovernanceService governance;
  @Autowired LibraryPermissionService permissions;
  @Autowired DocumentEditLeaseService leases;
  @Autowired DocumentMetadataService metadata;
  @Autowired MockMvc mvc;
  @MockitoSpyBean Clock clock;
  String owner, a, b, reader, admin;
  long library, document;
  final List<Long> additionalLibraries = new ArrayList<>();
  Instant start = Instant.parse("2026-11-15T10:00:00Z");

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      var url = c.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    doReturn(start).when(clock).instant();
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "lease_owner_" + suffix;
    a = "lease_a_" + suffix;
    b = "lease_b_" + suffix;
    reader = "lease_read_" + suffix;
    admin = "lease_admin_" + suffix;
    for (String actor : List.of(owner, a, b, reader, admin))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          actor,
          actor,
          actor.equals(admin) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "编辑占用", "");
    content.member(owner, library, id(a), "REVIEWER");
    content.member(owner, library, id(b), "EDITOR");
    content.member(owner, library, id(reader), "READER");
    document = content.upload(owner, library, "原始.md", bytes("已发布的正文"));
    content.transition(owner, document, 0, "submit");
    content.transition(a, document, 1, "approve");
  }

  @AfterEach
  void clean() {
    for (String table :
        List.of(
            "document_task",
            "document_edit_lease",
            "document_provenance_source",
            "document_provenance_library",
            "document_metadata_history",
            "document_metadata",
            "document_search_chunk",
            "document_text_chunk",
            "revision_text_chunk",
            "document_revision",
            "document_acl"))
      jdbc.update(
          "DELETE FROM "
              + table
              + " WHERE document_id IN (SELECT id FROM knowledge_document WHERE library_id=?)",
          library);
    jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", library);
    jdbc.update("DELETE FROM library_member WHERE library_id=?", library);
    jdbc.update("DELETE FROM knowledge_library WHERE id=?", library);
    for (long sourceLibrary : additionalLibraries) {
      jdbc.update("DELETE FROM library_member WHERE library_id=?", sourceLibrary);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", sourceLibrary);
    }
    jdbc.update("DELETE FROM app_user WHERE username IN (?,?,?,?,?)", owner, a, b, reader, admin);
  }

  long id(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  long version() {
    return repository.metadata(document).version();
  }

  byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  int failure(Runnable action) {
    return assertThrows(ApiException.class, action::run).status;
  }

  DocumentEditLeaseService.Proof proof(DocumentEditLeaseService.Granted granted) {
    return new DocumentEditLeaseService.Proof(granted.token(), granted.fence());
  }

  long create(String actor, DocumentEditLeaseService.Proof proof) {
    return revisions.create(actor, document, version(), "修订.md", bytes("新的版本内容"), "说明", proof);
  }

  String route() {
    return "/api/documents/" + document + "/edit-lease";
  }

  MockHttpSession session() {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    return session;
  }

  @Test
  void acquisitionExposesOccupantOnlyToCurrentWritersAndStoresOnlyDigest() throws Exception {
    assertFalse(leases.get(a, document).active());
    var grant = leases.acquire(a, document);
    assertEquals(start.plusSeconds(300), grant.expiresAt());
    assertTrue(leases.get(b, document).active());
    assertFalse(leases.get(b, document).mine());
    String stored =
        jdbc.queryForObject(
            "SELECT token_hash FROM document_edit_lease WHERE document_id=?",
            String.class,
            document);
    assertEquals(64, stored.length());
    assertNotEquals(grant.token(), stored);
    assertEquals(403, failure(() -> leases.get(reader, document)));
    assertEquals(404, failure(() -> leases.get(admin, document)));
    mvc.perform(get(route()).with(user(b)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.token").doesNotExist());
    assertFalse(grant.toString().contains(grant.token()));
    assertFalse(proof(grant).toString().contains(grant.token()));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE resource_id LIKE ?",
            Long.class,
            "%" + grant.token() + "%"));
  }

  @Test
  void sameAccountOtherWindowCannotAcquireRenewOrWriteWithoutProof() {
    var grant = leases.acquire(a, document);
    assertEquals(409, failure(() -> leases.acquire(a, document)));
    assertEquals(400, failure(() -> leases.renew(a, document, null)));
    assertEquals(409, failure(() -> create(a, null)));
    assertEquals(409, failure(() -> create(b, null)));
    assertEquals(409, failure(() -> create(b, proof(grant))));
  }

  @Test
  void owningProofCreatesDraftAndUpdatesNoteWhileVersionsStillProtectWrites() {
    var grant = leases.acquire(a, document);
    var proof = proof(grant);
    long before = version();
    long number = create(a, proof);
    assertEquals(409, failure(() -> revisions.editNote(a, document, number, 0, "无租约")));
    revisions.editNote(a, document, number, 0, "修改后的说明", proof);
    assertEquals(409, failure(() -> revisions.editNote(a, document, number, 0, "旧说明", proof)));
    assertEquals("修改后的说明", revisions.list(a, document).getFirst().changeNote());
    assertEquals(
        409, failure(() -> revisions.create(a, document, before, "旧.md", bytes("旧"), "", proof)));
  }

  @Test
  void expiryBoundaryAndGenerationPreventOldProofRenewalReleaseOrSubmission() {
    var old = leases.acquire(a, document);
    doReturn(start.plusSeconds(300)).when(clock).instant();
    assertFalse(leases.get(b, document).active());
    assertEquals(409, failure(() -> create(a, proof(old))));
    var next = leases.acquire(b, document);
    assertTrue(next.fence() > old.fence());
    assertNotEquals(old.token(), next.token());
    assertEquals(409, failure(() -> leases.renew(a, document, proof(old))));
    assertEquals(409, failure(() -> leases.release(a, document, proof(old))));
    assertEquals(409, failure(() -> create(a, proof(old))));
    assertTrue(leases.get(b, document).mine());
  }

  @Test
  void renewalRequiresCurrentProofAndReleaseInvalidatesIt() {
    var grant = leases.acquire(a, document);
    doReturn(start.plusSeconds(120)).when(clock).instant();
    var renewed = leases.renew(a, document, proof(grant));
    assertEquals(start.plusSeconds(420), renewed.expiresAt());
    assertEquals(grant.fence(), renewed.fence());
    leases.release(a, document, proof(grant));
    assertFalse(leases.get(b, document).active());
    assertEquals(409, failure(() -> create(a, proof(grant))));
    assertNotNull(leases.acquire(a, document));
  }

  @Test
  void legacyWritesRemainCompatibleOnlyWhenNoValidOccupantExists() {
    var grant = leases.acquire(a, document);
    assertEquals(409, failure(() -> create(b, null)));
    leases.release(a, document, proof(grant));
    assertTrue(create(b, null) > 1);
  }

  @Test
  void metadataRequiresTheHoldingWindowAndRejectsOldVersionsEvenWhenLeased() {
    long initial = version();
    var grant = leases.acquire(a, document);
    assertEquals(409, failure(() -> metadata.saveMetadata(a, document, "同账号另一页", "", "", initial)));
    assertEquals(
        409,
        failure(() -> metadata.saveMetadataV2(b, document, "其他编辑", "", "", initial, "INTERNAL")));
    assertEquals(
        409,
        failure(() -> metadata.saveMetadata(b, document, "借用凭证", "", "", initial, proof(grant))));
    assertEquals(initial, version());
    metadata.saveMetadataV2(a, document, "已保存", "资料室", "作者", initial, "SENSITIVE", proof(grant));
    assertEquals(
        409,
        failure(() -> metadata.saveMetadata(a, document, "旧版本覆盖", "", "", initial, proof(grant))));
    var latest = metadata.read(b, document);
    assertEquals(initial + 1, latest.version());
    assertEquals("已保存", latest.title());
    assertEquals("SENSITIVE", latest.securityLevel());
    assertEquals("资料室", latest.source());
    assertEquals("作者", latest.attribution());
    assertEquals(id(a), leases.get(b, document).holderId());
  }

  @Test
  void expiredMetadataProofCannotBeReplayedAfterExpiryOrReacquisition() throws Exception {
    var previous = leases.acquire(a, document);
    long initial = version();
    doReturn(start.plusSeconds(300)).when(clock).instant();
    assertEquals(
        409,
        failure(() -> metadata.saveMetadata(a, document, "过期", "", "", initial, proof(previous))));
    var next = leases.acquire(b, document);
    assertEquals(
        409,
        failure(() -> metadata.saveMetadata(a, document, "过期", "", "", initial, proof(previous))));
    metadata.saveMetadata(b, document, "新占用", "", "", initial, proof(next));
    leases.release(b, document, proof(next));
    metadata.saveMetadata(a, document, "兼容旧编辑器", "", "", version());
    assertEquals("兼容旧编辑器", metadata.read(a, document).title());
    long draft = content.upload(owner, library, "草稿.md", bytes("草稿正文"));
    metadata.saveMetadataV2(owner, draft, "新草稿标题", "", "", 0, "INTERNAL");
    assertEquals("新草稿标题", metadata.read(owner, draft).title());
  }

  @Test
  void bothHttpMetadataRoutesEnforceTheSameLeaseAsRevisionWrites() throws Exception {
    var grant = leases.acquire(a, document);
    for (String suffix : List.of("/metadata", "/metadata/v2")) {
      String endpoint = "/api/documents/" + document + suffix;
      String data =
          "{\"title\":\"test\",\"source\":\"\",\"attribution\":\"\",\"version\":"
              + version()
              + (suffix.endsWith("/v2") ? ",\"securityLevel\":\"INTERNAL\"}" : "}");
      var request =
          put(endpoint)
              .with(user(a))
              .session(session())
              .with(csrf())
              .contentType("application/json")
              .content(data);
      mvc.perform(request).andExpect(status().isConflict());
      mvc.perform(request.header("X-Edit-Lease", grant.token())).andExpect(status().isBadRequest());
      mvc.perform(request.header("X-Edit-Fence", grant.fence())).andExpect(status().isOk());
    }
  }

  @Test
  void textFileAndHistoricalRestoreCannotBypassAnActiveLease() throws Exception {
    var grant = leases.acquire(a, document);
    var file = new MockMultipartFile("file", "内容.md", "text/markdown", bytes("文件内容"));
    assertEquals(
        409,
        assertThrows(
                ApiException.class, () -> revisions.createFile(b, document, version(), file, ""))
            .status);
    assertEquals(409, failure(() -> revisions.restore(b, document, 1, version())));
    long restored = revisions.restore(a, document, 1, version(), proof(grant));
    assertTrue(restored > 1);
  }

  @Test
  void nonTextUploadCannotConsumeStorageBeforeLeaseAuthorization() {
    leases.acquire(a, document);
    var file =
        new MockMultipartFile("file", "文档.pdf", "application/pdf", bytes("invalid pdf fixture"));
    assertEquals(
        409,
        assertThrows(
                ApiException.class, () -> revisions.createFile(b, document, version(), file, ""))
            .status);
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_task WHERE document_id=? AND revision_number<>0",
            Long.class,
            document));
  }

  @Test
  void accountSecurityVersionAndDisableInvalidateOccupancy() {
    var grant = leases.acquire(a, document);
    jdbc.update("UPDATE app_user SET auth_version=auth_version+1 WHERE username=?", a);
    assertFalse(leases.get(b, document).active());
    assertEquals(409, failure(() -> leases.renew(a, document, proof(grant))));
    var next = leases.acquire(a, document);
    jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username=?", a);
    assertFalse(leases.get(b, document).active());
    assertTrue(leases.acquire(b, document).fence() > next.fence());
  }

  @Test
  void losingEditOrDocumentAclCannotKeepAnOccupantAlive() {
    leases.acquire(a, document);
    permissions.member(owner, library, id(a), List.of("READ", "REVIEW"));
    assertFalse(leases.get(b, document).active());
    var next = leases.acquire(b, document);
    governance.access(owner, document, true, List.of(id(owner), id(a)), version());
    assertTrue(leases.acquire(owner, document).fence() > next.fence());
    assertEquals(404, failure(() -> leases.get(b, document)));
  }

  @Test
  void revokedDerivedSourceInvalidatesProofAndDoesNotExposeOccupant() {
    var grant = leases.acquire(a, document);
    long source = content.createLibrary(owner, "来源", "");
    additionalLibraries.add(source);
    jdbc.update(
        "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        document,
        source);
    assertEquals(404, failure(() -> leases.renew(a, document, proof(grant))));
    assertTrue(leases.acquire(owner, document).fence() > grant.fence());
  }

  @Test
  void independentApprovalDoesNotNeedAnEditLease() {
    var grant = leases.acquire(b, document);
    long number = create(b, proof(grant));
    revisions.transition(b, document, number, 0, "submit");
    revisions.transition(a, document, number, 1, "approve");
    assertEquals(number, repository.metadata(document).contentRevision());
    assertTrue(leases.get(b, document).active());
  }

  @Test
  void expiryDuringFileWriteRollsBackRevisionTaskAndQuota() throws Exception {
    var grant = leases.acquire(a, document);
    long before = version();
    long quota =
        jdbc.queryForObject(
            "SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, library);
    var file =
        new MockMultipartFile("file", "迟到.pdf", "application/pdf", bytes("%PDF-1.7\nfixture")) {
          @Override
          public java.io.InputStream getInputStream() throws java.io.IOException {
            doReturn(start.plusSeconds(300)).when(clock).instant();
            return super.getInputStream();
          }
        };
    assertEquals(
        409,
        assertThrows(
                ApiException.class,
                () -> revisions.createFile(a, document, before, file, "", proof(grant)))
            .status);
    assertEquals(before, version());
    assertEquals(
        quota,
        jdbc.queryForObject(
            "SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, library));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_task WHERE document_id=? AND revision_number<>0",
            Long.class,
            document));
    assertEquals(1, revisions.list(b, document).size());
  }

  @Test
  void forgedFenceMalformedProofAndForcedPasswordChangeAreRejected() {
    var grant = leases.acquire(a, document);
    assertEquals(
        409,
        failure(
            () ->
                leases.renew(
                    a,
                    document,
                    new DocumentEditLeaseService.Proof(grant.token(), grant.fence() + 1))));
    assertEquals(
        400, failure(() -> DocumentEditLeaseService.proof(grant.token(), "9223372036854775808")));
    assertEquals(400, failure(() -> DocumentEditLeaseService.proof(grant.token(), null)));
    assertEquals(400, failure(() -> DocumentEditLeaseService.proof("a".repeat(10000), "1")));
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", a);
    assertFalse(leases.get(b, document).active());
    assertTrue(leases.acquire(b, document).fence() > grant.fence());
    assertEquals(403, failure(() -> leases.renew(a, document, proof(grant))));
  }

  @Test
  void concurrentAcquisitionsHaveOneWinner() throws Exception {
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var tasks = new ArrayList<Future<Boolean>>();
      for (String actor : List.of(a, b))
        tasks.add(
            pool.submit(
                () -> {
                  start.await();
                  try {
                    leases.acquire(actor, document);
                    return true;
                  } catch (ApiException conflict) {
                    assertEquals(409, conflict.status);
                    return false;
                  }
                }));
      start.countDown();
      int won = 0;
      for (var result : tasks) if (result.get(10, TimeUnit.SECONDS)) won++;
      assertEquals(1, won);
    }
  }

  @Test
  void httpControlsRequireCsrfStrictProofAndLeaseHeaders() throws Exception {
    mvc.perform(post(route()).with(user(a)).session(session())).andExpect(status().isForbidden());
    var grant = leases.acquire(a, document);
    for (String body :
        List.of(
            "{}",
            "{\"token\":\"" + grant.token() + "\",\"fence\":1.5}",
            "{\"token\":\"bad\",\"fence\":1}"))
      mvc.perform(
              post(route() + "/renew")
                  .with(user(a))
                  .session(session())
                  .with(csrf())
                  .contentType("application/json")
                  .content(body))
          .andExpect(status().isBadRequest());
    mvc.perform(
            multipart("/api/documents/" + document + "/versions")
                .file(new MockMultipartFile("file", "修订.txt", "text/plain", bytes("内容")))
                .param("currentVersion", Long.toString(version()))
                .with(user(a))
                .session(session())
                .with(csrf()))
        .andExpect(status().isConflict());
    mvc.perform(
            multipart("/api/documents/" + document + "/versions")
                .file(new MockMultipartFile("file", "修订.txt", "text/plain", bytes("内容")))
                .param("currentVersion", Long.toString(version()))
                .header("X-Edit-Lease", grant.token())
                .header("X-Edit-Fence", grant.fence())
                .with(user(a))
                .session(session())
                .with(csrf()))
        .andExpect(status().isOk());
    mvc.perform(
            post(route() + "/release")
                .with(user(a))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content("{\"token\":\"" + grant.token() + "\",\"fence\":" + grant.fence() + "}"))
        .andExpect(status().isNoContent());
  }
}
