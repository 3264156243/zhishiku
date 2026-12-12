package cn.zhixu.knowledge.integration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.GovernanceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ConnectorServiceTest {
  @Autowired ConnectorService connector;
  @Autowired cn.zhixu.knowledge.notification.WorkspaceSignals signals;
  @Autowired ContentRepository repository;
  @Autowired ContentService content;
  @Autowired GovernanceService governance;
  @Autowired WebhookService webhooks;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper mapper;
  @Autowired MockMvc mvc;
  @MockitoSpyBean LocalConnectorSource source;
  @MockitoSpyBean WebhookTransport transport;
  @TempDir Path folder;

  private String owner, reviewer, nonOwner;
  private long library;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "source_owner_" + suffix;
    reviewer = "source_review_" + suffix;
    nonOwner = "source_admin_" + suffix;
    newUser(owner, "ADMIN");
    long reviewerId = newUser(reviewer, "USER");
    newUser(nonOwner, "ADMIN");
    library = content.createLibrary(owner, "同步测试", "");
    content.member(owner, library, reviewerId, "REVIEWER");
    var fixture = new LocalConnectorSource(mapper, folder.toString(), library, "policy-source");
    doReturn(true).when(source).configured();
    doReturn(library).when(source).library();
    doReturn("policy-source").when(source).sourceId();
    doAnswer(ignored -> fixture.read()).when(source).read();
  }

  private long newUser(String name, String role) {
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " (?,'unused',?,?)",
        name,
        name,
        role);
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
  }

  @AfterEach
  void cleanup() {
    for (String table :
        List.of(
            "document_provenance_source",
            "document_provenance_library",
            "document_task",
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
    jdbc.update("DELETE FROM app_user WHERE username IN (?,?,?)", owner, reviewer, nonOwner);
  }

  private Map<String, String> file(String id, String text) throws Exception {
    return file(id, text.getBytes(StandardCharsets.UTF_8));
  }

  private Map<String, String> file(String id, byte[] bytes) throws Exception {
    String filename = id + ".txt";
    Files.write(folder.resolve(filename), bytes);
    return Map.of(
        "id",
        id,
        "op",
        "upsert",
        "file",
        filename,
        "sha256",
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
  }

  @SafeVarargs
  private final void batch(long from, Map<String, String>... changes) throws Exception {
    mapper.writeValue(
        folder.resolve("changes.json").toFile(),
        Map.of(
            "source", "policy-source", "from", from, "to", from + 1, "changes", List.of(changes)));
  }

  private long document(String id) {
    return jdbc.queryForObject(
        "SELECT document_id FROM connector_item WHERE library_id=? AND source_item=?",
        Long.class,
        library,
        id);
  }

  private long documentCount() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM knowledge_document WHERE library_id=?", Long.class, library);
  }

  private void publish(long id) {
    content.transition(owner, id, 0, "submit");
    content.transition(reviewer, id, 1, "approve");
  }

  @Test
  void endpointRequiresAdminOwnershipAndCsrf() throws Exception {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    for (String actor : List.of(reviewer, nonOwner)) {
      mvc.perform(get("/api/admin/connectors").with(user(actor)).session(session))
          .andExpect(status().is4xxClientError());
      mvc.perform(get("/api/admin/connectors/runs").with(user(actor)).session(session))
          .andExpect(status().is4xxClientError());
    }
    mvc.perform(get("/api/admin/connectors").with(user(owner)).session(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.active").value(true))
        .andExpect(jsonPath("$.directory").doesNotExist());
    mvc.perform(post("/api/admin/connectors/sync").with(user(owner)).session(session))
        .andExpect(status().isForbidden());
    batch(0, file("policy", "首份制度"));
    mvc.perform(post("/api/admin/connectors/sync").with(user(owner)).session(session).with(csrf()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.created").value(1));
    mvc.perform(get("/api/admin/connectors/runs").with(user(owner)).session(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.runs[0].outcome").value("SUCCEEDED"))
        .andExpect(jsonPath("$.runs[0].actor").value(owner))
        .andExpect(jsonPath("$.runs[0].created").value(1));
    mvc.perform(get("/api/admin/connectors/runs?limit=51").with(user(owner)).session(session))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/api/admin/connectors/runs?before=0").with(user(owner)).session(session))
        .andExpect(status().isBadRequest());
  }

  @Test
  void createsDraftReplaysAndRevisesWithoutReplacingPublishedVersion() throws Exception {
    batch(0, file("policy", "第一版"));
    assertEquals(1, connector.sync(owner).created());
    long id = document("policy");
    assertEquals("DRAFT", repository.metadata(id).status());
    assertTrue(connector.sync(owner).replay());
    assertEquals(1, documentCount());
    publish(id);
    batch(1, file("policy", "第二版"));
    assertEquals(1, connector.sync(owner).revised());
    assertEquals("第一版", content.read(owner, id).content());
    assertEquals(
        1L,
        jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM document_revision WHERE document_id=? AND state='DRAFT' AND change_note=?
            """,
            Long.class,
            id,
            "来源同步 policy-source / policy / 2"));
    assertEquals(2L, connector.status(owner).lastBatch().cursor());
    batch(2, file("policy", "第三版"));
    assertEquals(409, assertThrows(ApiException.class, () -> connector.sync(owner)).status);
    assertEquals(2L, connector.status(owner).lastBatch().cursor());
  }

  @Test
  void recyclesAndPreservesTombstonesIncludingUnknownDeletes() throws Exception {
    batch(0, file("policy", "受同步管理"));
    connector.sync(owner);
    long id = document("policy");
    batch(1, Map.of("id", "policy", "op", "delete"), Map.of("id", "old", "op", "delete"));
    assertEquals(1, connector.sync(owner).deleted());
    assertNotNull(repository.metadata(id).deletedAt());
    batch(2, file("policy", "不应复活"), file("old", "不应创建"));
    assertEquals(2, connector.sync(owner).skipped());
    assertEquals(1, documentCount());
    assertNotNull(repository.metadata(id).deletedAt());
  }

  @Test
  void sourceFailureAndInvalidDataRollBackWithAuditAndNoPathLeak() throws Exception {
    batch(0, file("policy", "首批"));
    connector.sync(owner);
    var delete = Map.of("id", "policy", "op", "delete");
    batch(1, delete, file("bad", new byte[] {(byte) 0xff}));
    assertEquals(400, assertThrows(ApiException.class, () -> connector.sync(owner)).status);
    assertNull(repository.metadata(document("policy")).deletedAt());
    assertEquals(1, documentCount());
    assertEquals(1L, connector.status(owner).lastBatch().cursor());
    Files.delete(folder.resolve("changes.json"));
    var failure = assertThrows(ApiException.class, () -> connector.sync(owner));
    assertFalse(failure.getMessage().contains(folder.toString()));
    var history = connector.history(owner, 20, null);
    assertEquals(3, history.runs().size());
    assertEquals(history.runs().getFirst(), history.activeFailure());
    assertNull(history.activeFailure().cursor());
    var rejected = history.runs().get(1);
    assertEquals(ConnectorService.FailureCode.BATCH_REJECTED, rejected.failureCode());
    assertEquals(2L, rejected.cursor());
    assertEquals(0, rejected.deleted());
    assertEquals(0, rejected.created());
    var payload = mapper.writeValueAsString(history);
    for (String privateDetail : List.of(folder.toString(), "bad.txt", "batch_digest"))
      assertFalse(payload.contains(privateDetail));
    assertEquals(
        2L,
        jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='CONNECTOR_SYNC_FAILED'
            """,
            Long.class,
            owner));
    assertNull(repository.metadata(document("policy")).deletedAt());
  }

  @Test
  void skipsManuallyRecycledDocumentsAndRejectsGapsOrConflictingReplays() throws Exception {
    batch(1, file("policy", "标号跳跃"));
    assertEquals(409, assertThrows(ApiException.class, () -> connector.sync(owner)).status);
    batch(0, file("policy", "首版"));
    connector.sync(owner);
    long id = document("policy");
    batch(0, file("policy", "已提交批次被改写"));
    assertEquals(409, assertThrows(ApiException.class, () -> connector.sync(owner)).status);
    governance.deleteDocument(owner, id, 0);
    batch(1, file("policy", "不得自动恢复"));
    assertEquals(1, connector.sync(owner).skipped());
    assertEquals(1, documentCount());
    assertNotNull(repository.metadata(id).deletedAt());
  }

  @Test
  void refusesMalformedDuplicateAndMismatchedPayloads() throws Exception {
    var original = file("policy", "原始");
    batch(0, original);
    Files.writeString(folder.resolve("policy.txt"), "不匹配");
    assertEquals(400, assertThrows(ApiException.class, () -> connector.sync(owner)).status);
    var payload = file("policy", "新文件");
    batch(0, payload, payload);
    assertEquals(400, assertThrows(ApiException.class, () -> connector.sync(owner)).status);
    batch(
        0,
        Map.of(
            "id",
            "policy",
            "op",
            "upsert",
            "file",
            "../policy.txt",
            "sha256",
            payload.get("sha256")));
    assertEquals(400, assertThrows(ApiException.class, () -> connector.sync(owner)).status);
    assertEquals(0, documentCount());
    assertNull(connector.status(owner).lastBatch());
  }

  @Test
  void concurrentSyncCreatesOneDocumentAndOneLibraryWebhook() throws Exception {
    doReturn(true).when(transport).configured();
    doReturn("a".repeat(64)).when(transport).fingerprint();
    webhooks.configure(owner, library, true, 0);
    batch(0, file("policy", "并发处理一样的增量"));
    try (var workers = Executors.newFixedThreadPool(2)) {
      var results =
          workers.invokeAll(List.<Callable<Integer>>of(this::syncOrConflict, this::syncOrConflict));
      int successes = 0;
      for (var result : results) successes += result.get();
      assertEquals(1, successes);
    }
    assertEquals(1, documentCount());
    assertEquals(1, webhooks.recent(owner, library).size());
    assertEquals("CONNECTOR_SYNC_COMPLETED", webhooks.recent(owner, library).getFirst().type());
    var lease = webhooks.claim();
    assertNotNull(lease);
    assertTrue(webhooks.admit(lease));
    webhooks.complete(lease, 200);
    assertEquals("SUCCEEDED", webhooks.recent(owner, library).getFirst().state());
  }

  @Test
  void pagesHistoryAndKeepsFailureVisibleUntilCommittedProgress() throws Exception {
    var first = file("policy", "第一份");
    batch(0, first);
    connector.sync(owner);
    batch(2);
    assertThrows(ApiException.class, () -> connector.sync(owner));
    batch(0, first);
    assertTrue(connector.sync(owner).replay());
    var newest = connector.history(owner, 1, null);
    assertEquals(ConnectorService.RunOutcome.REPLAYED, newest.runs().getFirst().outcome());
    assertEquals(0, newest.runs().getFirst().created());
    assertNotNull(newest.nextBefore());
    assertEquals(ConnectorService.RunOutcome.FAILED, newest.activeFailure().outcome());
    var earlier = connector.history(owner, 2, newest.nextBefore());
    assertEquals(newest.activeFailure(), earlier.runs().getFirst());
    assertEquals(ConnectorService.RunOutcome.SUCCEEDED, earlier.runs().getLast().outcome());
    assertEquals(earlier.activeFailure(), newest.activeFailure());
    assertNull(earlier.nextBefore());

    doReturn("different-source").when(source).sourceId();
    assertTrue(connector.history(owner, 20, null).runs().isEmpty());
    doReturn("policy-source").when(source).sourceId();
    batch(1);
    connector.sync(owner);
    assertNull(connector.history(owner, 1, null).activeFailure());
  }

  @Test
  void failedSyncHasOnePrivateNoticeUntilProgressIsCommitted() throws Exception {
    batch(1);
    assertThrows(ApiException.class, () -> connector.sync(owner));
    var notice = signals.get(owner).items().getFirst();
    assertEquals("SYNC_FAILED", notice.kind());
    assertNull(notice.documentId());
    assertFalse(notice.detail().contains("policy-source"));
    assertTrue(signals.get(reviewer).items().isEmpty());
    assertTrue(signals.get(nonOwner).items().isEmpty());
    assertThrows(ApiException.class, () -> connector.sync(owner));
    assertEquals(List.of(notice), signals.get(owner).items());
    batch(0);
    connector.sync(owner);
    assertTrue(signals.get(owner).items().isEmpty());
    batch(2);
    assertThrows(ApiException.class, () -> connector.sync(owner));
    assertNotEquals(notice.key(), signals.get(owner).items().getFirst().key());
  }

  @Test
  void emitsOneSanitizedLibraryWebhookPerFailureEpisode() throws Exception {
    doReturn(true).when(transport).configured();
    doReturn("a".repeat(64)).when(transport).fingerprint();
    webhooks.configure(owner, library, true, 0);
    batch(1);
    assertThrows(ApiException.class, () -> connector.sync(nonOwner));
    assertEquals(0, webhooks.recent(owner, library).size());
    assertThrows(ApiException.class, () -> connector.sync(owner));
    assertThrows(ApiException.class, () -> connector.sync(owner));
    assertEquals(1, webhooks.recent(owner, library).size());
    assertEquals(2, connector.history(owner, 20, null).runs().size());
    var lease = webhooks.claim();
    assertNotNull(lease);
    assertEquals("CONNECTOR_SYNC_FAILED", lease.event().type());
    assertNull(
        jdbc.queryForObject(
            "SELECT document_id FROM webhook_delivery WHERE id=?", Long.class, lease.id()));
    assertTrue(webhooks.admit(lease));
    webhooks.complete(lease, 200);

    batch(0);
    connector.sync(owner);
    batch(2);
    assertThrows(ApiException.class, () -> connector.sync(owner));
    assertEquals(
        List.of("CONNECTOR_SYNC_FAILED", "CONNECTOR_SYNC_COMPLETED", "CONNECTOR_SYNC_FAILED"),
        webhooks.recent(owner, library).stream().map(WebhookService.Delivery::type).toList());
  }

  private int syncOrConflict() {
    try {
      return connector.sync(owner).replay() ? 0 : 1;
    } catch (ApiException failure) {
      assertEquals(409, failure.status);
      return 0;
    }
  }
}
