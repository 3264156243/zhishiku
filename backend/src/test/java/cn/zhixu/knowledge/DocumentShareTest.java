package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.DocumentShareService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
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
class DocumentShareTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc mvc;
  @Autowired ContentService content;
  @Autowired DocumentShareService shares;
  String owner, author, recipient, peer, outsider;
  long library, document, authorId, recipientId;
  String route;
  static final String RESOLVE = "/api/document-shares/resolve";
  static final String STATUS = "/api/document-shares/status";
  static final String BODY = "share-original-body";

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "owner_" + suffix;
    author = "author_" + suffix;
    recipient = "recipient_" + suffix;
    peer = "peer_" + suffix;
    outsider = "outside_" + suffix;
    account(owner, "USER");
    authorId = account(author, "USER");
    recipientId = account(recipient, "USER");
    long peerId = account(peer, "USER");
    account(outsider, "ADMIN");
    library = content.createLibrary(owner, "分享测试知识库", "");
    content.member(owner, library, authorId, "EDITOR");
    content.member(owner, library, recipientId, "READER");
    content.member(owner, library, peerId, "READER");
    document = published("制度.txt");
    route = "/api/documents/" + document + "/shares";
  }

  private long published(String filename) {
    long id =
        content.upload(
            author,
            library,
            filename,
            (filename.equals("制度.txt") ? BODY : filename).getBytes(StandardCharsets.UTF_8));
    content.transition(author, id, 0, "submit");
    content.transition(owner, id, 1, "approve");
    return id;
  }

  private long account(String username, String role) {
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " (?,'unused',?,?)",
        username,
        username,
        role);
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, username);
  }

  private MockHttpSession session() {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    return session;
  }

  private void hidden(Runnable work) {
    assertEquals(404, assertThrows(ApiException.class, work::run).status);
  }

  private String linkId() {
    return shares.list(owner, document).getFirst().id();
  }

  @Test
  void recipientAloneCanOpenAndHttpCachesAreDisabled() throws Exception {
    String response =
        mvc.perform(
                post(route)
                    .with(user(owner))
                    .session(session())
                    .with(csrf())
                    .contentType("application/json")
                    .content("{\"recipient\":\"%s\",\"minutes\":60}".formatted(recipient)))
            .andExpect(status().isCreated())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    String token = new ObjectMapper().readTree(response).get("token").asText();
    String payload = "{\"token\":\"%s\"}".formatted(token);
    assertEquals(43, token.length());
    mvc.perform(post(RESOLVE).with(csrf()).contentType("application/json").content(payload))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            post(RESOLVE)
                .with(user(recipient))
                .session(session())
                .contentType("application/json")
                .content(payload))
        .andExpect(status().isForbidden());
    for (String actor : new String[] {peer, outsider, owner}) {
      mvc.perform(
              post(RESOLVE)
                  .with(user(actor))
                  .session(session())
                  .with(csrf())
                  .contentType("application/json")
                  .content(payload))
          .andExpect(status().isNotFound())
          .andExpect(jsonPath("$.content").doesNotExist());
    }
    mvc.perform(
            post(RESOLVE)
                .with(user(recipient))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(payload))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.content").value(BODY))
        .andExpect(jsonPath("$.documentId").doesNotExist())
        .andExpect(jsonPath("$.objectKey").doesNotExist());
    var saved =
        jdbc.queryForObject(
            "SELECT token_hash FROM document_share WHERE id=?", String.class, linkId());
    assertNotEquals(token, saved);
    assertEquals(64, saved.length());
    mvc.perform(get(route).with(user(owner)).session(session()))
        .andExpect(jsonPath("$[0].recipient").value(recipient))
        .andExpect(jsonPath("$[0].token").doesNotExist())
        .andExpect(jsonPath("$[0].tokenHash").doesNotExist());
    assertEquals(1L, auditCount("DOCUMENT_SHARE_CREATED"));
    assertEquals(1L, auditCount("DOCUMENT_SHARE_OPENED"));
  }

  @Test
  void statusRevalidatesPermissionsAndVersionWithoutReturningOrAuditingBody() throws Exception {
    var link = shares.create(author, document, recipient, 60);
    String payload = "{\"token\":\"%s\"}".formatted(link.token());
    mvc.perform(post(STATUS).with(csrf()).contentType("application/json").content(payload))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            post(STATUS)
                .with(user(peer))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(payload))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.content").doesNotExist());
    long version = content.read(recipient, document).version();
    mvc.perform(
            post(STATUS)
                .with(user(recipient))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(payload))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.documentVersion").value(version))
        .andExpect(jsonPath("$.title").doesNotExist())
        .andExpect(jsonPath("$.content").doesNotExist());
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    assertEquals(version + 1, shares.status(recipient, link.token()).documentVersion());
    assertEquals(0L, auditCount("DOCUMENT_SHARE_OPENED"));
    shares.revoke(owner, document, linkId());
    hidden(() -> shares.status(recipient, link.token()));

    var current = shares.create(author, document, recipient, 60);
    jdbc.update(
        "UPDATE document_share SET expires_at=? WHERE id=?",
        Timestamp.from(Instant.now().minusSeconds(10)),
        linkId());
    hidden(() -> shares.status(recipient, current.token()));
  }

  @Test
  void ownerOrAuthorCanManageAndRecipientNeedsItsOwnPermission() {
    hidden(() -> shares.create(owner, document, outsider, 60));
    hidden(() -> shares.create(owner, document, owner, 60));
    hidden(() -> shares.create(peer, document, recipient, 60));
    hidden(() -> shares.list(outsider, document));
    assertEquals(
        400,
        assertThrows(ApiException.class, () -> shares.create(owner, document, recipient, 0))
            .status);
    long draft =
        content.upload(author, library, "草稿.txt", "draft body".getBytes(StandardCharsets.UTF_8));
    hidden(() -> shares.create(author, draft, recipient, 60));
    shares.create(author, document, recipient, 60);
    assertEquals(1, shares.list(author, document).size());
    shares.create(owner, document, recipient, 60);
    assertEquals(1, shares.list(author, document).size());
    assertEquals(2, shares.list(owner, document).size());
    String ownerLink =
        jdbc.queryForObject(
            "SELECT id FROM document_share WHERE document_id=? AND creator_id<>?",
            String.class,
            document,
            authorId);
    hidden(() -> shares.revoke(author, document, ownerLink));
  }

  @Test
  void revocationRejectsTheLinkAndIsAuditedOnce() throws Exception {
    var link = shares.create(author, document, recipient, 60);
    String id = linkId();
    long other = published("另一份制度.txt");
    hidden(() -> shares.revoke(owner, other, id));
    hidden(() -> shares.revoke(recipient, document, id));
    assertEquals(BODY, shares.resolve(recipient, link.token()).content());
    mvc.perform(delete(route + "/" + id).with(user(owner)).session(session()))
        .andExpect(status().isForbidden());
    mvc.perform(delete(route + "/" + id).with(user(owner)).session(session()).with(csrf()))
        .andExpect(status().isNoContent());
    hidden(() -> shares.resolve(recipient, link.token()));
    shares.revoke(owner, document, id);
    assertNotNull(shares.list(owner, document).getFirst().revokedAt());
    assertEquals(1L, auditCount("DOCUMENT_SHARE_REVOKED"));
    assertEquals(BODY, content.read(recipient, document).content());
  }

  @Test
  void expiresAndCannotReturnDeletedDocument() {
    var link = shares.create(author, document, recipient, 60);
    jdbc.update(
        "UPDATE document_share SET expires_at=? WHERE id=?",
        Timestamp.from(Instant.now().minusSeconds(10)),
        linkId());
    hidden(() -> shares.resolve(recipient, link.token()));
    var current = shares.create(author, document, recipient, 60);
    jdbc.update("UPDATE knowledge_document SET deleted_at=CURRENT_TIMESTAMP WHERE id=?", document);
    hidden(() -> shares.resolve(recipient, current.token()));
    assertEquals(0L, auditCount("DOCUMENT_SHARE_OPENED"));
  }

  @Test
  void participantPermissionsAndAccountStatusAreRevalidated() {
    var link = shares.create(author, document, recipient, 60);
    jdbc.update("UPDATE app_user SET enabled=FALSE WHERE id=?", authorId);
    hidden(() -> shares.resolve(recipient, link.token()));
    jdbc.update("UPDATE app_user SET enabled=TRUE WHERE id=?", authorId);
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE id=?", recipientId);
    hidden(() -> shares.resolve(recipient, link.token()));
    jdbc.update("UPDATE app_user SET must_change_password=FALSE WHERE id=?", recipientId);
    jdbc.update(
        "DELETE FROM library_member WHERE library_id=? AND user_id=?", library, recipientId);
    hidden(() -> shares.resolve(recipient, link.token()));
    content.member(owner, library, recipientId, "READER");
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    jdbc.update("INSERT INTO document_acl(document_id,user_id) VALUES (?,?)", document, authorId);
    hidden(() -> shares.resolve(recipient, link.token()));
    jdbc.update(
        "INSERT INTO document_acl(document_id,user_id) VALUES (?,?)", document, recipientId);
    assertEquals(BODY, shares.resolve(recipient, link.token()).content());
    jdbc.update("DELETE FROM library_member WHERE library_id=? AND user_id=?", library, authorId);
    hidden(() -> shares.resolve(recipient, link.token()));
  }

  @Test
  void documentValidityReplacementAndSourcePermissionsStillApply() {
    var link = shares.create(author, document, recipient, 60);
    long replacement = published("新版制度.txt");
    jdbc.update(
        "UPDATE document_metadata SET replacement_document_id=? WHERE document_id=?",
        replacement,
        document);
    hidden(() -> shares.resolve(recipient, link.token()));
    hidden(() -> shares.create(author, document, recipient, 60));
    jdbc.update(
        "UPDATE document_metadata SET replacement_document_id=NULL,expires_at=? WHERE"
            + " document_id=?",
        Timestamp.from(Instant.now().minusSeconds(3600)),
        document);
    hidden(() -> shares.resolve(recipient, link.token()));
    jdbc.update("UPDATE document_metadata SET expires_at=NULL WHERE document_id=?", document);
    long source = content.createLibrary(owner, "来源知识库", "");
    content.member(owner, source, authorId, "EDITOR");
    jdbc.update(
        "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        document,
        source);
    hidden(() -> shares.resolve(recipient, link.token()));
    content.member(owner, source, recipientId, "READER");
    assertEquals(BODY, shares.resolve(recipient, link.token()).content());
  }

  private long auditCount(String action) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_event WHERE action=? AND resource_id IN (SELECT id FROM"
            + " document_share WHERE document_id=?)",
        Long.class,
        action,
        document);
  }
}
