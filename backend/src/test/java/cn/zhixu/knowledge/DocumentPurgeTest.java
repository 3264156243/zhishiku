package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.storage.LocalObjectStore;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.*;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

class DocumentPurgeTest extends RecycleLifecycleTest {
  @Autowired DocumentPurgeService purges;
  @Autowired PurgeObjectCleanup cleanup;
  @Autowired PurgeLedgerStatusService ledger;
  @MockitoSpyBean LocalObjectStore objectStore;

  @BeforeEach
  void resetLedgerHeartbeat() {
    jdbc.update("UPDATE purge_ledger_worker_state SET last_seen_at=NULL,last_code=NULL WHERE id=1");
  }

  @Test
  void erasureCreatesPendingLedgerInSameTransaction() {
    jdbc.update(
        "INSERT INTO governance_notice_delivery(document_id,user_id,expires_at,stage,delivered_at)"
            + " VALUES (?,?,CURRENT_TIMESTAMP(6),'EXPIRED',CURRENT_TIMESTAMP(6))",
        document,
        id(owner));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_review_assignment WHERE document_id=?",
            Integer.class,
            document));
    jdbc.update(
        "INSERT INTO"
            + " document_review_event(document_id,revision_number,round_number,action,actor_name,reason,source_version)"
            + " VALUES (?,0,1,'REJECT','合成审核人','不得在销毁后保留的业务原因',1)",
        document);
    String generation = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO embedding_migration_target(library_id,version_no,model,dimensions,created_by)"
            + " SELECT library_id,1,'fixture',4096,? FROM knowledge_document WHERE id=?",
        owner,
        document);
    jdbc.update(
        "INSERT INTO"
            + " embedding_target_generation(id,document_id,library_id,target_version,content_revision,document_version,provider,model,dimensions,profile_sha256,plan_sha256,total_chunks,created_by)"
            + " SELECT ?,id,library_id,1,content_revision,version,'fixture','fixture',4096,?,?,1,?"
            + " FROM knowledge_document WHERE id=?",
        generation,
        "0".repeat(64),
        "0".repeat(64),
        owner,
        document);
    jdbc.update(
        "INSERT INTO"
            + " embedding_target_chunk(generation_id,document_id,chunk_number,segment_index,start_offset,end_offset,embedding)"
            + " VALUES (?,?,0,-1,0,1,?)",
        generation,
        document,
        new byte[16384]);
    String snapshot = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO"
            + " embedding_target_job(generation_id,document_id,library_id,actor,actor_auth_version,state)"
            + " SELECT ?,id,library_id,?,0,'QUEUED' FROM knowledge_document WHERE id=?",
        generation,
        owner,
        document);
    jdbc.update(
        "INSERT INTO"
            + " embedding_index_snapshot(id,document_id,source_build_id,document_version,content_revision,model,dimensions,chunk_count,chunk_algorithm,chunk_max_code_points,chunk_min_boundary_code_points,integrity_sha256)"
            + " VALUES (?,?,?,0,1,'fixture',1024,1,'fixture',240,100,?)",
        snapshot,
        document,
        UUID.randomUUID().toString(),
        "0".repeat(64));
    jdbc.update(
        "INSERT INTO"
            + " embedding_snapshot_chunk(document_id,snapshot_id,chunk_number,segment_index,start_offset,end_offset,embedding)"
            + " VALUES (?,?,0,-1,0,1,?)",
        document,
        snapshot,
        new byte[4096]);
    jdbc.update(
        "INSERT INTO"
            + " embedding_index_publication(document_id,build_id,document_version,content_revision,model,dimensions,chunk_count,chunk_algorithm,chunk_max_code_points,chunk_min_boundary_code_points)"
            + " VALUES (?,?,0,1,'fixture',1024,1,'fixture',240,100)",
        document,
        UUID.randomUUID().toString());
    jdbc.update(
        "INSERT INTO"
            + " embedding_job(document_id,library_id,actor_id,actor_auth_version,content_revision,run_id,source,state,next_attempt_at,updated_at)"
            + " SELECT"
            + " id,library_id,?,0,content_revision,?,'MANUAL','QUEUED',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6)"
            + " FROM knowledge_document WHERE id=?",
        id(owner),
        UUID.randomUUID().toString(),
        document);
    jdbc.update(
        "INSERT INTO embedding_job_stage(document_id,run_id,chunk_number,embedding) SELECT"
            + " document_id,run_id,0,? FROM embedding_job WHERE document_id=?",
        new byte[4096],
        document);
    mature();
    assertTrue(reviews.review(owner, document).unfinishedTasks() > 0);
    assertEquals(1, governance.capacity(owner, library).usedDocuments());
    erase();
    for (String table :
        List.of(
            "document_review_assignment", "document_review_event", "governance_notice_delivery"))
      assertEquals(
          0,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM " + table + " WHERE document_id=?", Integer.class, document));
    assertEquals(0, governance.capacity(owner, library).usedDocuments());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_job WHERE document_id=?",
            Integer.class,
            document));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_chunk WHERE document_id=?",
            Integer.class,
            document));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_generation WHERE document_id=?",
            Integer.class,
            document));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_index_snapshot WHERE document_id=?",
            Integer.class,
            document));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_snapshot_chunk WHERE document_id=?",
            Integer.class,
            document));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_index_publication WHERE document_id=?",
            Integer.class,
            document));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_job WHERE document_id=?", Integer.class, document));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_job_stage WHERE document_id=?",
            Integer.class,
            document));
    assertEquals("PENDING", ledger.status(owner, document).state());
    assertFalse(ledger.status(owner, document).workerOnline());
    assertEquals(
        jdbc.queryForObject(
            "SELECT request_hash FROM document_purge WHERE document_id=?", String.class, document),
        jdbc.queryForObject(
            "SELECT request_hash FROM purge_ledger_outbox WHERE document_id=?",
            String.class,
            document));
  }

  @Test
  void ledgerStatusAndRetryRequireCurrentManageAndActualRead() {
    mature();
    erase();
    for (String actor : List.of(editor, reader, outsider)) {
      assertEquals(404, failure(() -> ledger.status(actor, document)));
      assertEquals(404, failure(() -> ledger.retry(actor, document)));
    }
    jdbc.update("DELETE FROM library_member WHERE library_id=? AND user_id=?", library, id(owner));
    assertEquals(404, failure(() -> ledger.status(owner, document)));
  }

  @Test
  void ledgerRetryIsAuditedThrottledAndKeepsFailureHistory() {
    mature();
    erase();
    jdbc.update(
        "UPDATE purge_ledger_outbox SET attempts=3,last_code='LEDGER_UNAVAILABLE' WHERE"
            + " document_id=?",
        document);
    var pending = ledger.retry(owner, document);
    assertEquals(3, pending.attempts());
    assertEquals("LEDGER_UNAVAILABLE", pending.lastCode());
    assertEquals(409, failure(() -> ledger.retry(owner, document)));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE action='PURGE_LEDGER_RETRY_REQUESTED' AND"
                + " resource_id=?",
            Long.class,
            Long.toString(document)));
  }

  @Test
  void synchronizedLedgerRetryDoesNotCreateAnotherRequest() {
    mature();
    erase();
    jdbc.update(
        "UPDATE purge_ledger_outbox SET state='SYNCED',synced_at=CURRENT_TIMESTAMP WHERE"
            + " document_id=?",
        document);
    assertEquals("SYNCED", ledger.retry(owner, document).state());
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE action='PURGE_LEDGER_RETRY_REQUESTED' AND"
                + " resource_id=?",
            Long.class,
            Long.toString(document)));
  }

  @Test
  void staleWorkerHeartbeatNeverShowsAsConnected() {
    mature();
    erase();
    jdbc.update(
        "UPDATE purge_ledger_worker_state SET last_seen_at=? WHERE id=1",
        Timestamp.from(Instant.now().minusSeconds(120)));
    assertFalse(ledger.status(owner, document).workerOnline());
    jdbc.update(
        "UPDATE purge_ledger_worker_state SET last_seen_at=? WHERE id=1",
        Timestamp.from(Instant.now()));
    assertTrue(ledger.status(owner, document).workerOnline());
    jdbc.update("UPDATE purge_ledger_worker_state SET last_code='LEDGER_UNVERIFIED' WHERE id=1");
    assertFalse(ledger.status(owner, document).workerOnline());
  }

  @Test
  void retryAuditFailureRollsBackRequestAndDueTime() {
    mature();
    erase();
    var before =
        jdbc.queryForMap(
            "SELECT next_attempt_at,retry_requested_at FROM purge_ledger_outbox WHERE"
                + " document_id=?",
            document);
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("PURGE_LEDGER_RETRY_REQUESTED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> ledger.retry(owner, document));
    assertEquals(
        before,
        jdbc.queryForMap(
            "SELECT next_attempt_at,retry_requested_at FROM purge_ledger_outbox WHERE"
                + " document_id=?",
            document));
  }

  @AfterEach
  void cleanReceipts() {
    reset(objectStore);
    var keys =
        jdbc.queryForList(
            "SELECT o.object_key FROM purge_object_cleanup o JOIN document_purge p ON"
                + " p.document_id=o.document_id WHERE p.library_id=?",
            String.class,
            library);
    for (String key : keys)
      if (Files.isRegularFile(storage.path(key), LinkOption.NOFOLLOW_LINKS)) storage.remove(key);
    jdbc.update("DELETE FROM document_purge WHERE library_id=?", library);
  }

  void mature() {
    recycle();
    jdbc.update(
        "UPDATE knowledge_document SET deleted_at=? WHERE id=?",
        Timestamp.from(Instant.now().minus(31, java.time.temporal.ChronoUnit.DAYS)),
        document);
  }

  DocumentPurgeService.Commit input(DocumentPurgeService.Plan p) {
    return new DocumentPurgeService.Commit(
        p.documentVersion(),
        p.holdVersion(),
        p.fingerprint(),
        UUID.randomUUID().toString(),
        p.title(),
        "业务资料保留期届满");
  }

  DocumentPurgeService.Receipt erase() {
    return purges.purge(owner, document, input(purges.preview(owner, document)));
  }

  String queuedObject() throws Exception {
    document =
        imports.submit(
            editor,
            library,
            new MockMultipartFile(
                "file", "原件.pdf", "application/pdf", bytes("%PDF-purge-fixture")));
    String key = repository.metadata(document).objectKey();
    mature();
    return key;
  }

  @Test
  void matureInlineContentAndVersionsAreErasedWithPermanentTombstone() {
    long size = quota();
    mature();
    var receipt = erase();
    assertEquals(size, receipt.logicalBytes());
    assertEquals(0, quota());
    assertEquals(0, repository.metadata(document).byteSize());
    assertEquals("", repository.document(document).content());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT LENGTH(original_data) FROM knowledge_document WHERE id=?",
            Integer.class,
            document));
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT SUM(LENGTH(original_data)+LENGTH(content)) FROM document_revision WHERE"
                + " document_id=?",
            Long.class,
            document));
    assertEquals(410, failure(this::restore));
    assertTrue(governance.recycledDocuments(owner, library).isEmpty());
    jdbc.update("UPDATE knowledge_document SET deleted_at=NULL WHERE id=?", document);
    index.rebuild(document);
    assertEquals(0, chunks());
    assertEquals(404, failure(() -> content.read(reader, document)));
  }

  @Test
  void thirtyDayRuleAndTypedNameAreEnforcedBeforeAnyMutation() {
    recycle();
    var early = purges.preview(owner, document);
    assertFalse(early.eligible());
    assertEquals(409, failure(() -> purges.purge(owner, document, input(early))));
    jdbc.update(
        "UPDATE knowledge_document SET deleted_at=? WHERE id=?",
        Timestamp.from(Instant.now().minus(31, java.time.temporal.ChronoUnit.DAYS)),
        document);
    var p = purges.preview(owner, document);
    var good = input(p);
    var wrong =
        new DocumentPurgeService.Commit(
            good.documentVersion(),
            good.holdVersion(),
            good.fingerprint(),
            good.requestId(),
            "另一份资料",
            good.reason());
    assertEquals(400, failure(() -> purges.purge(owner, document, wrong)));
    assertTrue(quota() > 0);
    assertEquals("恢复索引秘密100", repository.document(document).content());
  }

  @Test
  void newFreezeRejectsOldPreviewAndPersistsIndependentReasonAudit() {
    mature();
    var old = input(purges.preview(owner, document));
    holds.set(owner, document, 0, true, "诉讼保留");
    assertEquals(409, failure(() -> purges.purge(owner, document, old)));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_retention_event WHERE document_id=? AND"
                + " action='PURGE_BLOCKED' AND reason='诉讼保留' AND actor=?",
            Long.class,
            document,
            owner));
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_purge WHERE document_id=?", Long.class, document));
  }

  @Test
  void holdVersionAndMetadataVersionChangesRequireNewPreview() {
    mature();
    var old = input(purges.preview(owner, document));
    holds.set(owner, document, 0, true, "核查");
    holds.set(owner, document, 1, false, "结束核查");
    assertEquals(409, failure(() -> purges.purge(owner, document, old)));
    var latest = input(purges.preview(owner, document));
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    assertEquals(409, failure(() -> purges.purge(owner, document, latest)));
  }

  @Test
  void retryReturnsOriginalReceiptAndNeverReleasesCapacityTwice() {
    mature();
    var in = input(purges.preview(owner, document));
    var first = purges.purge(owner, document, in);
    assertEquals(first, purges.purge(owner, document, in));
    assertEquals(0, quota());
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE resource_id=? AND"
                + " action='DOCUMENT_PERMANENTLY_ERASED'",
            Long.class,
            Long.toString(document)));
    var changed =
        new DocumentPurgeService.Commit(
            in.documentVersion(),
            in.holdVersion(),
            in.fingerprint(),
            in.requestId(),
            in.confirmation(),
            "另一原因");
    assertEquals(410, failure(() -> purges.purge(owner, document, changed)));
  }

  @Test
  void concurrentDuplicateSubmissionHasOneDestructionTransaction() throws Exception {
    mature();
    var in = input(purges.preview(owner, document));
    try (var pool = Executors.newFixedThreadPool(2)) {
      var gate = new CountDownLatch(1);
      Callable<DocumentPurgeService.Receipt> action =
          () -> {
            gate.await();
            return purges.purge(owner, document, in);
          };
      var first = pool.submit(action);
      var second = pool.submit(action);
      gate.countDown();
      assertEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
    }
    assertEquals(0, quota());
  }

  @Test
  void currentMembershipAclAndSourceRightsStillApplyToPurgeAndReceipt() {
    governance.access(owner, document, true, List.of(id(owner)), version());
    mature();
    var in = input(purges.preview(owner, document));
    for (String actor : List.of(editor, reader, outsider))
      assertEquals(404, failure(() -> purges.purge(actor, document, in)));
    erase();
    jdbc.update("DELETE FROM library_member WHERE library_id=? AND user_id=?", library, id(owner));
    assertEquals(404, failure(() -> purges.purge(owner, document, in)));
    assertEquals(404, failure(() -> purges.receipt(owner, document)));
  }

  @Test
  void erasedContentCannotAcquireNewHoldOrReappearInReview() {
    mature();
    erase();
    assertEquals(410, failure(() -> holds.set(owner, document, 0, true, "过晚冻结")));
    assertEquals(410, failure(() -> reviews.review(owner, document)));
    assertEquals(410, failure(() -> purges.preview(owner, document)));
  }

  @Test
  void auditFailureRollsBackPayloadQuotaReceiptAndCleanupQueue() throws Exception {
    String key = queuedObject();
    long used = quota();
    var in = input(purges.preview(owner, document));
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(eq(owner), eq("DOCUMENT_PERMANENTLY_ERASED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> purges.purge(owner, document, in));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM purge_ledger_outbox WHERE document_id=?",
            Integer.class,
            document));
    assertEquals(used, quota());
    assertEquals(key, repository.metadata(document).objectKey());
    assertTrue(Files.exists(storage.path(key)));
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_purge WHERE document_id=?", Long.class, document));
  }

  @Test
  void physicalFailureIsDurableAndManualRetryCompletes() throws Exception {
    String key = queuedObject();
    erase();
    assertTrue(Files.exists(storage.path(key)));
    doThrow(new IllegalStateException("disk offline"))
        .when(objectStore)
        .removeVerified(eq(key), anyLong(), anyString());
    assertTrue(cleanup.next(document, true));
    assertEquals("STORAGE_UNAVAILABLE", purges.receipt(owner, document).lastCode());
    assertTrue(Files.exists(storage.path(key)));
    reset(objectStore);
    assertTrue(cleanup.next(document, true));
    assertEquals(0, purges.receipt(owner, document).pendingObjects());
    assertFalse(Files.exists(storage.path(key)));
    assertFalse(cleanup.next(document, true));
  }

  @Test
  void sharedOriginalIsPreservedUntilLastDocumentReferenceIsErased() throws Exception {
    String key = queuedObject();
    erase();
    long first = document;
    long other =
        imports.submit(
            editor,
            library,
            new MockMultipartFile(
                "file", "共用原件.pdf", "application/pdf", bytes("%PDF-purge-fixture")));
    String replaced = repository.metadata(other).objectKey();
    jdbc.update("UPDATE knowledge_document SET object_key=? WHERE id=?", key, other);
    jdbc.update("UPDATE document_task SET source_object_key=? WHERE document_id=?", key, other);
    storage.remove(replaced);
    cleanup.next(first, true);
    assertEquals("REFERENCED", purges.receipt(owner, first).lastCode());
    assertTrue(Files.exists(storage.path(key)));
    document = other;
    mature();
    erase();
    cleanup.next(first, true);
    assertFalse(Files.exists(storage.path(key)));
    cleanup.next(other, true);
    assertEquals(0, purges.receipt(owner, first).pendingObjects());
    assertEquals(0, purges.receipt(owner, other).pendingObjects());
  }

  @Test
  void corruptOriginalIsNotDeletedAndRemainsRetryable() throws Exception {
    String key = queuedObject();
    byte[] original = Files.readAllBytes(storage.path(key));
    erase();
    Files.write(storage.path(key), bytes("replaced-data"));
    cleanup.next(document, true);
    assertTrue(Files.exists(storage.path(key)));
    assertEquals(1, purges.receipt(owner, document).pendingObjects());
    Files.write(storage.path(key), original);
    cleanup.next(document, true);
    assertFalse(Files.exists(storage.path(key)));
  }

  @Test
  void nonRegularObjectIsNotFollowedOrDeleted() throws Exception {
    String key = queuedObject();
    byte[] original = Files.readAllBytes(storage.path(key));
    erase();
    Files.delete(storage.path(key));
    Files.createDirectory(storage.path(key));
    cleanup.next(document, true);
    assertTrue(Files.isDirectory(storage.path(key)));
    Files.delete(storage.path(key));
    Files.write(storage.path(key), original);
    cleanup.next(document, true);
    assertFalse(Files.exists(storage.path(key)));
  }

  @Test
  void crashAfterPhysicalRemovalCanReconcileMissingObjectWithoutRevival() throws Exception {
    String key = queuedObject();
    erase();
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(eq("storage-cleaner"), eq("PURGE_OBJECT_COMPLETED"), anyString(), any());
    assertThrows(IllegalStateException.class, () -> cleanup.next(document, true));
    assertFalse(Files.exists(storage.path(key)));
    assertEquals(1, purges.receipt(owner, document).pendingObjects());
    reset(audit);
    cleanup.next(document, true);
    assertEquals(0, purges.receipt(owner, document).pendingObjects());
    assertEquals(410, failure(this::restore));
  }

  @Test
  void backupGuardBlocksPhysicalRemovalUntilSnapshotFinishes() throws Exception {
    String key = queuedObject();
    erase();
    var locked = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var backup =
          pool.submit(
              () ->
                  new TransactionTemplate(manager)
                      .execute(
                          tx -> {
                            jdbc.queryForObject(
                                "SELECT id FROM storage_snapshot_guard WHERE id=1 FOR UPDATE",
                                Integer.class);
                            locked.countDown();
                            await(release);
                            return true;
                          }));
      assertTrue(locked.await(10, TimeUnit.SECONDS));
      var deletion = pool.submit(() -> cleanup.next(document, true));
      try {
        assertThrows(TimeoutException.class, () -> deletion.get(150, TimeUnit.MILLISECONDS));
        assertTrue(Files.exists(storage.path(key)));
      } finally {
        release.countDown();
      }
      assertTrue(backup.get(10, TimeUnit.SECONDS));
      assertTrue(deletion.get(10, TimeUnit.SECONDS));
    } finally {
      release.countDown();
    }
    assertFalse(Files.exists(storage.path(key)));
  }

  @Test
  void newlyProtectedPendingObjectCannotBeRemoved() throws Exception {
    String key = queuedObject();
    erase();
    jdbc.update(
        "INSERT INTO"
            + " document_retention_hold(document_id,active,version,reason,changed_by,changed_at)"
            + " VALUES (?,TRUE,1,'保护','运维',CURRENT_TIMESTAMP)",
        document);
    cleanup.next(document, true);
    assertEquals("RETENTION_HOLD", purges.receipt(owner, document).lastCode());
    assertTrue(Files.exists(storage.path(key)));
  }

  @Test
  void invalidObjectReferenceFailsBeforeContentMutation() {
    mature();
    jdbc.update("UPDATE knowledge_document SET object_key='../outside' WHERE id=?", document);
    try {
      assertEquals(409, failure(() -> purges.preview(owner, document)));
    } finally {
      jdbc.update("UPDATE knowledge_document SET object_key=NULL WHERE id=?", document);
    }
  }

  @Test
  void historyHasCurrentLibraryScopeAndReceiptDoesNotExposeObjectKeys() throws Exception {
    mature();
    erase();
    assertEquals(1, purges.history(owner, library, Long.MAX_VALUE).items().size());
    assertEquals(404, failure(() -> purges.history(outsider, library, Long.MAX_VALUE)));
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(get("/api/documents/{id}/purge", document).session(session).with(user(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.objectKey").doesNotExist())
        .andExpect(jsonPath("$.title").doesNotExist());
    mvc.perform(get("/api/documents/{id}/purge", document)).andExpect(status().isUnauthorized());
    mvc.perform(
            post("/api/documents/{id}/purge", document)
                .session(session)
                .with(user(owner))
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden());
  }
}
