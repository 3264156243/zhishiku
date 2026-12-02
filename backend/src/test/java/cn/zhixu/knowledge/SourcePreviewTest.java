package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.processing.ParserClient;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Transactional
class SourcePreviewTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired GovernanceService governance;
  @Autowired cn.zhixu.knowledge.content.RevisionService revisions;
  @Autowired MockMvc mvc;
  @MockitoBean ParserClient parser;
  String owner, author, reader, outsider;
  long library, document, authorId, readerId;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "preview_owner_" + suffix;
    author = "preview_author_" + suffix;
    reader = "preview_reader_" + suffix;
    outsider = "preview_admin_" + suffix;
    for (String name : List.of(owner, author, reader, outsider)) {
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role)"
              + " VALUES (?,'unused',?,?)",
          name,
          name,
          name.equals(outsider) ? "ADMIN" : "USER");
    }
    authorId = id(author);
    readerId = id(reader);
    library = content.createLibrary(owner, "原件预览权限", "");
    content.member(owner, library, authorId, "EDITOR");
    content.member(owner, library, readerId, "READER");
    document =
        content.upload(author, library, "可视原件.txt", "original".getBytes(StandardCharsets.UTF_8));
    content.transition(author, document, 0, "submit");
    content.transition(owner, document, 1, "approve");
    // Fixture content is verified by its real stored hash, while the renderer is mocked.
    jdbc.update("UPDATE knowledge_document SET media_type='image/png' WHERE id=?", document);
    when(parser.preview(any(), eq("png"), eq(1)))
        .thenReturn(new ParserClient.Preview("preview-pixels", null, 1, null));
  }

  long id(String name) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
  }

  @Test
  void readableMemberCanPreviewWithoutDownloadGrantAndAuditsSeparately() throws Exception {
    assertEquals("preview-pixels", governance.preview(reader, document, 1, 1).image());
    assertEquals(
        403,
        assertThrows(
                ApiException.class,
                () ->
                    governance.download(
                        reader, document, (name, size) -> new java.io.ByteArrayOutputStream()))
            .status);
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE action='DOCUMENT_PREVIEWED' AND resource_id=?",
            Long.class,
            Long.toString(document)));
  }

  @Test
  void documentAclAndSystemAdministratorDoNotBypassPreviewBoundary() {
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    jdbc.update("INSERT INTO document_acl(document_id,user_id) VALUES (?,?)", document, authorId);
    for (String name : List.of(owner, reader, outsider)) {
      assertEquals(
          404,
          assertThrows(ApiException.class, () -> governance.preview(name, document, 1, 1)).status);
    }
    verifyNoInteractions(parser);
  }

  @Test
  void staleRevisionAndInvalidPagesFailBeforeRendering() {
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> governance.preview(reader, document, 2, 1)).status);
    for (int page : List.of(0, 2001)) {
      assertEquals(
          400,
          assertThrows(ApiException.class, () -> governance.preview(reader, document, 1, page))
              .status);
    }
    verifyNoInteractions(parser);
  }

  @Test
  void revokedMembershipAndDraftVisibilityAreRechecked() {
    jdbc.update("UPDATE knowledge_document SET status='DRAFT' WHERE id=?", document);
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> governance.preview(reader, document, 1, 1)).status);
    jdbc.update("UPDATE knowledge_document SET status='PUBLISHED' WHERE id=?", document);
    jdbc.update("DELETE FROM library_member WHERE library_id=? AND user_id=?", library, readerId);
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> governance.preview(reader, document, 1, 1)).status);
    verifyNoInteractions(parser);
  }

  @Test
  void endpointRequiresCsrfAndNeverCachesThePreview() throws Exception {
    String url = "/api/documents/" + document + "/preview?revision=1";
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(post(url).with(user(reader)).session(session)).andExpect(status().isForbidden());
    mvc.perform(post(url).with(user(reader)).session(session).with(csrf()))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.image").value("preview-pixels"));
  }

  @Test
  void accountDisabledWhileRendererRunsCannotReceivePreview() {
    when(parser.preview(any(), eq("png"), eq(1)))
        .thenAnswer(
            call -> {
              jdbc.update("UPDATE app_user SET enabled=FALSE WHERE id=?", readerId);
              return new ParserClient.Preview("hidden", null, 1, null);
            });
    assertThrows(ApiException.class, () -> governance.preview(reader, document, 1, 1));
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE action='DOCUMENT_PREVIEWED' AND resource_id=?",
            Long.class,
            Long.toString(document)));
  }

  void historicalImage() {
    jdbc.update(
        "UPDATE document_revision SET media_type='image/png' WHERE document_id=? AND"
            + " revision_number=1",
        document);
  }

  @Test
  void historyUsesExactRevisionBytesAndMetadataEvenWhenCurrentChanges() throws Exception {
    historicalImage();
    jdbc.update(
        "UPDATE knowledge_document SET filename='new.pdf',content_revision=2,content='new body'"
            + " WHERE id=?",
        document);
    when(parser.preview(any(), eq("png"), eq(1)))
        .thenAnswer(
            call -> {
              assertArrayEquals(
                  "original".getBytes(StandardCharsets.UTF_8),
                  ((java.io.InputStream) call.getArgument(0)).readAllBytes());
              return new ParserClient.Preview("history-pixels", null, 1, null);
            });
    var old = revisions.source(reader, document, 1);
    assertEquals("可视原件.txt", old.filename());
    assertEquals("original", old.content());
    assertEquals(1, old.contentRevision());
    assertEquals("history-pixels", revisions.sourcePreview(reader, document, 1, 1).image());
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE action='REVISION_PREVIEWED' AND resource_id=?",
            Long.class,
            Long.toString(document)));
    assertFalse(
        jdbc.queryForObject(
            "SELECT can_download FROM library_member WHERE library_id=? AND user_id=?",
            Boolean.class,
            library,
            readerId));
  }

  @Test
  void historyEndpointsRequireCsrfNeverCacheAndDoNotExposeStorageKey() throws Exception {
    historicalImage();
    String url = "/api/documents/" + document + "/versions/1";
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(get(url + "/source").session(session).with(user(reader)))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.contentRevision").value(1))
        .andExpect(jsonPath("$.objectKey").doesNotExist());
    mvc.perform(post(url + "/preview").session(session).with(user(reader)))
        .andExpect(status().isForbidden());
    mvc.perform(post(url + "/preview").session(session).with(user(reader)).with(csrf()))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.image").value("preview-pixels"));
    mvc.perform(get(url + "/source")).andExpect(status().isUnauthorized());
  }

  @Test
  void unpublishedAndUnparsedHistoryCannotBeReadByOrdinaryMember() {
    historicalImage();
    jdbc.update("UPDATE document_revision SET state='DRAFT' WHERE document_id=?", document);
    assertEquals(
        404, assertThrows(ApiException.class, () -> revisions.source(reader, document, 1)).status);
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> revisions.sourcePreview(reader, document, 1, 1))
            .status);
    assertEquals("original", revisions.source(author, document, 1).content());
    jdbc.update("UPDATE document_revision SET parse_state='QUEUED' WHERE document_id=?", document);
    assertEquals(
        409, assertThrows(ApiException.class, () -> revisions.source(author, document, 1)).status);
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> revisions.sourcePreview(author, document, 1, 1))
            .status);
    verifyNoInteractions(parser);
  }

  @Test
  void historicalSourceHonorsCurrentAclAndDoesNotGiveSystemAdminAccess() {
    historicalImage();
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    jdbc.update("INSERT INTO document_acl(document_id,user_id) VALUES (?,?)", document, authorId);
    for (String name : List.of(owner, reader, outsider)) {
      assertEquals(
          404, assertThrows(ApiException.class, () -> revisions.source(name, document, 1)).status);
      assertEquals(
          404,
          assertThrows(ApiException.class, () -> revisions.sourcePreview(name, document, 1, 1))
              .status);
    }
    verifyNoInteractions(parser);
  }

  @Test
  void purgedHistoryReturnsGoneRatherThanCurrentContent() {
    historicalImage();
    jdbc.update(
        "UPDATE document_revision SET purged_at=CURRENT_TIMESTAMP WHERE document_id=?", document);
    assertEquals(
        410, assertThrows(ApiException.class, () -> revisions.source(reader, document, 1)).status);
    assertEquals(
        410,
        assertThrows(ApiException.class, () -> revisions.sourcePreview(reader, document, 1, 1))
            .status);
    verifyNoInteractions(parser);
  }

  @Test
  void membershipRevokedDuringHistoricalRenderPreventsResponseAndSuccessAudit() {
    historicalImage();
    when(parser.preview(any(), eq("png"), eq(1)))
        .thenAnswer(
            call -> {
              jdbc.update(
                  "DELETE FROM library_member WHERE library_id=? AND user_id=?", library, readerId);
              return new ParserClient.Preview("hidden", null, 1, null);
            });
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> revisions.sourcePreview(reader, document, 1, 1))
            .status);
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE action='REVISION_PREVIEWED' AND resource_id=?",
            Long.class,
            Long.toString(document)));
  }

  @Test
  void mustChangePasswordAndDisabledAccountCannotOpenHistory() {
    historicalImage();
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE id=?", readerId);
    assertEquals(
        403, assertThrows(ApiException.class, () -> revisions.source(reader, document, 1)).status);
    assertEquals(
        403,
        assertThrows(ApiException.class, () -> revisions.sourcePreview(reader, document, 1, 1))
            .status);
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE id=?", readerId);
    assertThrows(ApiException.class, () -> revisions.source(reader, document, 1));
    assertThrows(ApiException.class, () -> revisions.sourcePreview(reader, document, 1, 1));
    verifyNoInteractions(parser);
  }

  @Test
  void corruptHistoricalBytesAreRejectedBeforeRendering() {
    historicalImage();
    jdbc.update(
        "UPDATE document_revision SET original_data=? WHERE document_id=?",
        "corrupt".getBytes(StandardCharsets.UTF_8),
        document);
    assertEquals(
        503,
        assertThrows(ApiException.class, () -> revisions.sourcePreview(reader, document, 1, 1))
            .status);
    verifyNoInteractions(parser);
  }

  @Test
  void historicalPageBoundsAndUnsupportedFormatFailBeforeRendering() {
    historicalImage();
    for (int page : List.of(0, 2001))
      assertEquals(
          400,
          assertThrows(ApiException.class, () -> revisions.sourcePreview(reader, document, 1, page))
              .status);
    jdbc.update(
        "UPDATE document_revision SET media_type='text/plain' WHERE document_id=?", document);
    assertEquals(
        415,
        assertThrows(ApiException.class, () -> revisions.sourcePreview(reader, document, 1, 1))
            .status);
    verifyNoInteractions(parser);
  }

  @Test
  void versionSnapshotCarriesTheSameDocumentCasAsPublishedRows() {
    long next = revisions.create(author, document, content.read(author, document).version(), "新.txt", "200".getBytes(StandardCharsets.UTF_8), "");
    revisions.transition(author, document, next, 0, "submit");
    revisions.transition(owner, document, next, 1, "approve");
    var snapshot = revisions.snapshot(reader, document);
    assertEquals(content.read(reader, document).version(), snapshot.documentVersion());
    assertEquals(2, snapshot.versions().size());
    assertEquals(next, snapshot.versions().getFirst().number());
    assertTrue(snapshot.versions().getFirst().current());
    assertEquals(1, revisions.restore(author, document, 1, snapshot.documentVersion()) - next);
  }

  @Test
  void snapshotEndpointDoesNotExposeAnotherLibrarysMetadata() throws Exception {
    var session = new MockHttpSession();session.setAttribute("accountVersion", 0L);
    mvc.perform(get("/api/documents/{id}/versions/snapshot", document).session(session).with(user(reader)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.documentVersion").value(2))
        .andExpect(jsonPath("$.versions[0].number").value(1));
    mvc.perform(get("/api/documents/{id}/versions/snapshot", document).session(session).with(user(outsider)))
        .andExpect(status().isNotFound());
  }
}
