package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.processing.ParserClient;
import cn.zhixu.knowledge.processing.TaskService;
import cn.zhixu.knowledge.search.SearchIndexRepository;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class RecycleLifecycleTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ContentRepository repository;
  @Autowired GovernanceService governance;
  @Autowired RecycleReviewService reviews;
  @Autowired RetentionHoldService holds;
  @Autowired RevisionService revisions;
  @Autowired SearchIndexRepository index;
  @Autowired TaskService tasks;
  @Autowired cn.zhixu.knowledge.processing.DocumentImportService imports;
  @Autowired cn.zhixu.knowledge.storage.LocalObjectStore storage;
  @Autowired PlatformTransactionManager manager;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  String owner, editor, reader, outsider;
  long library, document;

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      String url = c.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "recycle_owner_" + suffix;
    editor = "recycle_edit_" + suffix;
    reader = "recycle_read_" + suffix;
    outsider = "recycle_admin_" + suffix;
    for (String actor : List.of(owner, editor, reader, outsider))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          actor,
          actor,
          actor.equals(outsider) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "回收治理专项", "");
    content.member(owner, library, id(editor), "EDITOR");
    content.member(owner, library, id(reader), "READER");
    document = publish("政策.txt", "恢复索引秘密100");
  }

  @AfterEach
  void cleanup() {
    reset(audit);
    var keys =
        jdbc.queryForList(
            "SELECT object_key FROM knowledge_document WHERE library_id=? UNION SELECT r.object_key"
                + " FROM document_revision r JOIN knowledge_document d ON d.id=r.document_id WHERE"
                + " d.library_id=?",
            String.class,
            library,
            library);
    for (String table :
        List.of(
            "document_retention_event",
            "document_retention_hold",
            "document_embedding_chunk",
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
    jdbc.update(
        "DELETE FROM app_user WHERE username IN (?,?,?,?)", owner, editor, reader, outsider);
    keys.stream().filter(Objects::nonNull).forEach(storage::remove);
  }

  long id(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  long publish(String name, String body) {
    long d = content.upload(editor, library, name, bytes(body));
    content.transition(editor, d, 0, "submit");
    content.transition(owner, d, 1, "approve");
    return d;
  }

  long version() {
    return repository.metadata(document).version();
  }

  int chunks() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=?", Integer.class, document);
  }

  long quota() {
    return jdbc.queryForObject(
        "SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, library);
  }

  void recycle() {
    governance.deleteDocument(owner, document, version());
  }

  void restore() {
    governance.restoreDocument(owner, document, version());
  }

  int failure(Runnable work) {
    return assertThrows(ApiException.class, work::run).status;
  }

  @Test
  void recycleEvictsIndexRestoreRebuildsWithoutChangingAclOrCapacity() {
    governance.access(owner, document, true, List.of(id(owner), id(editor)), version());
    long quota = quota();
    assertTrue(chunks() > 0);
    recycle();
    assertEquals(0, chunks());
    assertEquals(404, failure(() -> content.read(editor, document)));
    assertEquals(0, reviews.review(owner, document).searchChunks());
    restore();
    assertEquals("恢复索引秘密100", content.read(editor, document).content());
    assertTrue(chunks() > 0);
    assertEquals(404, failure(() -> content.read(reader, document)));
    assertEquals(quota, quota());
  }

  @Test
  void delayedRebuildCannotReinsertRecycledTextOrSegmentedPayload() {
    document = publish("分段.txt", "分段".repeat(40000));
    recycle();
    for (int i = 0; i < 3; i++) index.rebuild(document);
    assertEquals(0, chunks());
    assertNotNull(repository.metadata(document).deletedAt());
    restore();
    assertTrue(chunks() >= 3);
  }

  @Test
  void rebuildWaitingForDeleteCommitSeesTombstone() throws Exception {
    var deleted = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var started = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var deleting =
          pool.submit(
              () ->
                  new TransactionTemplate(manager)
                      .execute(
                          tx -> {
                            recycle();
                            deleted.countDown();
                            await(release);
                            return true;
                          }));
      assertTrue(deleted.await(10, TimeUnit.SECONDS));
      var rebuilding =
          pool.submit(
              () -> {
                started.countDown();
                index.rebuild(document);
                return true;
              });
      try {
        assertTrue(started.await(10, TimeUnit.SECONDS));
        assertThrows(TimeoutException.class, () -> rebuilding.get(150, TimeUnit.MILLISECONDS));
      } finally {
        release.countDown();
      }
      assertTrue(deleting.get(10, TimeUnit.SECONDS));
      assertTrue(rebuilding.get(10, TimeUnit.SECONDS));
    } finally {
      release.countDown();
    }
    assertEquals(0, chunks());
  }

  @Test
  void deleteWaitingForIndexCommitStillClearsAllEntries() throws Exception {
    var rebuilt = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var rebuilding =
          pool.submit(
              () ->
                  new TransactionTemplate(manager)
                      .execute(
                          tx -> {
                            index.rebuild(document);
                            rebuilt.countDown();
                            await(release);
                            return true;
                          }));
      assertTrue(rebuilt.await(10, TimeUnit.SECONDS));
      var deleting =
          pool.submit(
              () -> {
                recycle();
                return true;
              });
      try {
        assertThrows(TimeoutException.class, () -> deleting.get(150, TimeUnit.MILLISECONDS));
      } finally {
        release.countDown();
      }
      assertTrue(rebuilding.get(10, TimeUnit.SECONDS));
      assertTrue(deleting.get(10, TimeUnit.SECONDS));
    } finally {
      release.countDown();
    }
    assertEquals(0, chunks());
    assertNotNull(repository.metadata(document).deletedAt());
  }

  static void await(CountDownLatch gate) {
    try {
      assertTrue(gate.await(10, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RuntimeException(e);
    }
  }

  @Test
  void recycleAuditFailureRollsBackMarkerAndIndex() {
    int old = chunks();
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("DOCUMENT_RECYCLED"), anyString(), any());
    assertThrows(IllegalStateException.class, this::recycle);
    assertNull(repository.metadata(document).deletedAt());
    assertEquals(old, chunks());
  }

  @Test
  void restoreAuditFailureDoesNotRestoreContentOrIndex() {
    recycle();
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("DOCUMENT_RESTORED"), anyString(), any());
    assertThrows(IllegalStateException.class, this::restore);
    assertNotNull(repository.metadata(document).deletedAt());
    assertEquals(0, chunks());
  }

  @Test
  void restoreAndReviewCannotBypassCurrentAclOrMembership() {
    governance.access(owner, document, true, List.of(id(owner), id(editor)), version());
    recycle();
    jdbc.update("DELETE FROM document_acl WHERE document_id=? AND user_id=?", document, id(owner));
    for (String actor : List.of(owner, outsider, editor, reader)) {
      assertEquals(404, failure(() -> reviews.review(actor, document)));
      assertEquals(404, failure(() -> governance.restoreDocument(actor, document, version())));
    }
    assertEquals(0, chunks());
  }

  @Test
  void revokedSourceDependencyAlsoBlocksRecycledDocumentRestore() {
    long source = publish("来源.txt", "依赖来源");
    jdbc.update(
        "INSERT INTO"
            + " document_provenance_source(document_id,source_document_id,source_library_id,source_version,dependency_kind)"
            + " VALUES (?,?,?,?,'REQUIRED')",
        document,
        source,
        library,
        repository.metadata(source).version());
    recycle();
    governance.deleteDocument(owner, source, repository.metadata(source).version());
    assertEquals(404, failure(this::restore));
    assertEquals(404, failure(() -> reviews.review(owner, document)));
  }

  @Test
  void expiredRecoveryIsVisibleButCannotBeRestored() {
    recycle();
    jdbc.update(
        "UPDATE knowledge_document SET deleted_at=? WHERE id=?",
        Timestamp.from(Instant.now().minus(31, ChronoUnit.DAYS)),
        document);
    assertFalse(reviews.review(owner, document).restorable());
    assertFalse(governance.recycledDocuments(owner, library).getFirst().restorable());
    assertEquals(409, failure(this::restore));
    assertEquals(0, chunks());
  }

  @Test
  void reviewCountsEveryRetainedVersionOnceAndKeepsFreezeAcrossRestore() {
    long next = revisions.create(editor, document, version(), "新版.txt", bytes("金额200"), "");
    revisions.transition(editor, document, next, 0, "submit");
    revisions.transition(owner, document, next, 1, "approve");
    revisions.create(editor, document, version(), "草稿.txt", bytes("金额300"), "");
    holds.set(owner, document, 0, true, "核查 <b>不得清理</b>");
    long quota = quota();
    long before = version();
    recycle();
    var review = reviews.review(owner, document);
    assertEquals(3, review.retainedVersions());
    assertEquals(1, review.unfinishedVersions());
    assertEquals(quota, review.logicalBytes());
    assertTrue(review.hold().active());
    assertEquals(before + 1, review.documentVersion());
    assertEquals(before + 1, version());
    restore();
    assertTrue(holds.get(owner, document).active());
    assertEquals(quota, quota());
  }

  @Test
  void unpublishedDraftReviewCountsCurrentOriginalWithoutInventingRevision() {
    long draft = content.upload(editor, library, "未发布.txt", bytes("未发布正文"));
    governance.deleteDocument(editor, draft, 0);
    var review = reviews.review(owner, draft);
    assertEquals(0, review.retainedVersions());
    assertEquals(bytes("未发布正文").length, review.logicalBytes());
    governance.restoreDocument(owner, draft, review.documentVersion());
    assertEquals("DRAFT", content.read(editor, draft).status());
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=?", Long.class, draft));
  }

  @Test
  void cancelledLeaseCannotWriteLateParseAfterRecycleAndRestore() throws Exception {
    long queued =
        imports.submit(
            editor,
            library,
            new org.springframework.mock.web.MockMultipartFile(
                "file", "排队.pdf", "application/pdf", bytes("%PDF-fixture")));
    // Own an acquired lease for this fixture; do not claim another test's pending work.
    String token = UUID.randomUUID().toString();
    jdbc.update(
        "UPDATE document_task SET"
            + " state='RUNNING',lease_token=?,lease_until=?,attempts=1,version=version+1 WHERE"
            + " document_id=?",
        token,
        Timestamp.from(Instant.now().plusSeconds(180)),
        queued);
    jdbc.update("UPDATE knowledge_document SET parse_state='RUNNING' WHERE id=?", queued);
    long task =
        jdbc.queryForObject("SELECT id FROM document_task WHERE document_id=?", Long.class, queued);
    var lease =
        new TaskService.Lease(
            task,
            queued,
            library,
            id(editor),
            repository.metadata(queued).objectKey(),
            "pdf",
            token,
            1,
            4,
            0);
    governance.deleteDocument(owner, queued, repository.metadata(queued).version());
    governance.restoreDocument(owner, queued, repository.metadata(queued).version());
    tasks.succeed(
        lease,
        new ParserClient.Result(
            List.of(new ParserClient.Segment("第1页", "旧解析回包", 1, null, null, null)), List.of()));
    assertEquals("CANCELLED", repository.metadata(queued).parseState());
    assertFalse(content.read(editor, queued).content().contains("旧解析回包"));
  }

  @Test
  void libraryRecycleRestoreRebuildExcludesIndividuallyDeletedDocuments() {
    long other = publish("其他.txt", "另一份正文");
    recycle();
    governance.lifecycle(
        owner,
        library,
        "delete",
        jdbc.queryForObject(
            "SELECT version FROM knowledge_library WHERE id=?", Long.class, library));
    index.rebuild(other);
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=?", Long.class, other));
    governance.lifecycle(
        owner,
        library,
        "restore",
        jdbc.queryForObject(
            "SELECT version FROM knowledge_library WHERE id=?", Long.class, library));
    assertEquals(0, chunks());
    assertTrue(
        jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=?", Long.class, other)
            > 0);
  }

  @Test
  void reviewEndpointIsPrivateUncachedAndStaleRestoreIsRejected() throws Exception {
    recycle();
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(get("/api/documents/{id}/recycle-review", document))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            get("/api/documents/{id}/recycle-review", document).session(session).with(user(owner)))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.restorable").value(true))
        .andExpect(jsonPath("$.objectKey").doesNotExist());
    mvc.perform(
            post("/api/documents/{id}/restore", document)
                .session(session)
                .with(user(owner))
                .contentType("application/json")
                .content("{\"version\":" + version() + "}"))
        .andExpect(status().isForbidden());
    long stale = version();
    restore();
    assertEquals(409, failure(() -> reviews.review(owner, document)));
    assertEquals(409, failure(() -> governance.restoreDocument(owner, document, stale)));
  }

  @Test
  void libraryRecoveryDeadlineAndCurrentPermissionsAreCheckedOnEveryRead() throws Exception {
    long before = jdbc.queryForObject(
        "SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
    governance.lifecycle(owner, library, "archive", before);
    governance.lifecycle(owner, library, "delete", before + 1);
    var entry = governance.recycledLibraries(owner).getFirst();
    assertEquals(library, entry.id());
    assertTrue(entry.restorable());
    assertEquals("ARCHIVED", entry.restoreState());
    assertEquals(entry.deletedAt().plus(30, ChronoUnit.DAYS), entry.restoreUntil());
    assertTrue(governance.recycledLibraries(editor).isEmpty());
    assertTrue(governance.recycledLibraries(reader).isEmpty());
    assertEquals(404, failure(() -> governance.lifecycle(editor, library, "restore", entry.version())));
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(get("/api/libraries/recycle-bin").session(session).with(user(owner)))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$[0].restorable").value(true))
        .andExpect(jsonPath("$[0].restoreState").value("ARCHIVED"));
    jdbc.update("UPDATE knowledge_library SET deleted_at=? WHERE id=?",
        Timestamp.from(Instant.now().minus(31, ChronoUnit.DAYS)), library);
    var expired = governance.recycledLibraries(owner).getFirst();
    assertFalse(expired.restorable());
    assertEquals(409, failure(() -> governance.lifecycle(owner, library, "restore", expired.version())));
    assertEquals("DELETED", jdbc.queryForObject(
        "SELECT state FROM knowledge_library WHERE id=?", String.class, library));
  }

  @Test
  void libraryRestoreRetainsArchiveAndRollsBackOnAuditFailure() {
    long before = jdbc.queryForObject(
        "SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
    governance.lifecycle(owner, library, "archive", before);
    governance.lifecycle(owner, library, "delete", before + 1);
    var entry = governance.recycledLibraries(owner).getFirst();
    doThrow(new IllegalStateException("fixture audit unavailable"))
        .when(audit).record(owner, "LIBRARY_RESTORE", "LIBRARY", library);
    assertThrows(IllegalStateException.class,
        () -> governance.lifecycle(owner, library, "restore", entry.version()));
    assertEquals(entry, governance.recycledLibraries(owner).getFirst());
    assertEquals(0, chunks());
    reset(audit);
    governance.lifecycle(owner, library, "restore", entry.version());
    assertEquals("ARCHIVED", jdbc.queryForObject(
        "SELECT state FROM knowledge_library WHERE id=?", String.class, library));
    assertTrue(chunks() > 0);
    assertEquals(409, failure(() -> governance.lifecycle(owner, library, "restore", entry.version())));
  }
}
