package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.DocumentMetadataService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.notification.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * Committed transactions: delivery races and audit rollback must not be masked by test rollback.
 */
@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@Import(GovernanceDeliveryTest.TestTime.class)
class GovernanceDeliveryTest {
  static final Instant NOW = Instant.parse("2026-11-14T08:00:00.123456Z");

  static class MutableClock extends Clock {
    volatile Instant current = NOW;

    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    public Clock withZone(ZoneId zone) {
      return Clock.fixed(current, zone);
    }

    public Instant instant() {
      return current;
    }
  }

  @TestConfiguration
  static class TestTime {
    @Bean
    @Primary
    MutableClock deliveryClock() {
      return new MutableClock();
    }
  }

  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired DocumentMetadataService metadata;
  @Autowired GovernanceService governance;
  @Autowired GovernanceTodoService todos;
  @Autowired ReminderPolicyService policies;
  @Autowired GovernanceDeliveryService delivery;
  @Autowired MutableClock clock;
  @MockitoSpyBean AuditService audit;
  final List<Long> libraries = new ArrayList<>();
  String owner, editor;
  long library;

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      var url = c.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Disposable database required");
    }
    clock.current = NOW;
    String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "delivery_owner_" + suffix;
    editor = "delivery_editor_" + suffix;
    for (String actor : List.of(owner, editor))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,'USER')",
          actor,
          actor);
    library = library();
    jdbc.update(
        "UPDATE governance_delivery_cursor SET last_library_id=0,version=version+1 WHERE id=1");
  }

  long id(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  long library() {
    long value = content.createLibrary(owner, "投递回归", "");
    libraries.add(value);
    content.member(owner, value, id(editor), "EDITOR");
    return value;
  }

  long doc(Instant expiry) {
    long d =
        content.upload(
            editor,
            library,
            "投递资料.txt",
            ("合成投递资料正文 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
    content.transition(editor, d, 0, "submit");
    content.transition(owner, d, 1, "approve");
    metadata.saveValidity(owner, d, null, expiry, null, 2);
    return d;
  }

  long version(long d) {
    return jdbc.queryForObject("SELECT version FROM knowledge_document WHERE id=?", Long.class, d);
  }

  long receipts() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM governance_notice_delivery WHERE user_id IN (?,?)",
        Long.class,
        id(owner),
        id(editor));
  }

  long deliveredAudit() {
    return jdbc
        .queryForList("SELECT id FROM knowledge_document WHERE library_id=?", Long.class, library)
        .stream()
        .mapToLong(
            d ->
                jdbc.queryForObject(
                    "SELECT COUNT(*) FROM audit_event WHERE actor='system:governance' AND"
                        + " action='GOVERNANCE_NOTICE_DELIVERED' AND resource_type='DOCUMENT' AND"
                        + " resource_id=?",
                    Long.class,
                    String.valueOf(d)))
        .sum();
  }

  @AfterEach
  void cleanup() {
    reset(audit);
    for (long l : libraries) {
      for (long d :
          jdbc.queryForList("SELECT id FROM knowledge_document WHERE library_id=?", Long.class, l))
        jdbc.update(
            "DELETE FROM audit_event WHERE actor='system:governance' AND resource_type='DOCUMENT'"
                + " AND resource_id=?",
            String.valueOf(d));
      for (String table :
          List.of(
              "document_metadata_history",
              "governance_todo_acknowledgement",
              "governance_notice_delivery",
              "document_metadata",
              "document_search_chunk",
              "document_tag",
              "document_text_chunk",
              "revision_text_chunk",
              "document_revision",
              "document_acl",
              "document_task"))
        jdbc.update(
            "DELETE FROM "
                + table
                + " WHERE document_id IN (SELECT id FROM knowledge_document WHERE library_id=?)",
            l);
      jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", l);
      jdbc.update("DELETE FROM library_reminder_policy WHERE library_id=?", l);
      jdbc.update("DELETE FROM library_member WHERE library_id=?", l);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", l);
    }
    for (String actor : List.of(owner, editor)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", actor);
      jdbc.update("DELETE FROM app_user WHERE username=?", actor);
    }
    jdbc.update(
        "UPDATE governance_delivery_cursor SET last_library_id=0,version=version+1 WHERE id=1");
  }

  @Test
  void deliveryWithoutPageReadIsDurableAndIdempotent() {
    long d = doc(NOW);
    assertEquals(1, delivery.deliver(library, 200));
    assertEquals(0, delivery.deliver(library, 200));
    assertEquals(1, receipts());
    assertEquals(1, deliveredAudit());
    var item = todos.list(owner, "pending", 0, 20).items().getFirst();
    assertEquals(d, item.documentId());
    assertEquals(NOW, item.deliveredAt());
  }

  @Test
  void zeroDayWindowUsesInclusiveExpiryAndNoEarlyDelivery() {
    policies.save(owner, library, true, 0, 0);
    doc(NOW.plusNanos(1000));
    assertEquals(0, delivery.deliver(library, 20));
    clock.current = NOW.plusNanos(1000);
    assertEquals(1, delivery.deliver(library, 20));
    assertEquals("EXPIRED", todos.list(owner, "pending", 0, 20).items().getFirst().stage());
  }

  @Test
  void advanceWindowHasMicrosecondBoundary() {
    doc(NOW.plus(Duration.ofDays(7)));
    doc(NOW.plus(Duration.ofDays(7)).plusNanos(1000));
    assertEquals(1, delivery.deliver(library, 20));
  }

  @Test
  void acknowledgedSoonStillGetsSeparateExpiredEventWithoutRenewal() {
    Instant expiry = NOW.plusSeconds(1);
    long d = doc(expiry);
    long before = version(d);
    assertEquals(1, delivery.deliver(library, 20));
    todos.acknowledge(owner, d, expiry, "DUE_SOON");
    clock.current = expiry;
    assertEquals(1, delivery.deliver(library, 20));
    assertEquals(2, receipts());
    assertEquals("EXPIRED", todos.list(owner, "pending", 0, 20).items().getFirst().stage());
    assertEquals(before, version(d));
    assertEquals(expiry, metadata.read(owner, d).expiresAt());
  }

  @Test
  void acknowledgementBeforeScanDoesNotGenerateUnreadDelivery() {
    long d = doc(NOW);
    todos.acknowledge(owner, d, NOW, "EXPIRED");
    assertEquals(0, delivery.deliver(library, 20));
    assertEquals(0, receipts());
  }

  @Test
  void disableShrinkAndReenableReuseEventAndAcknowledgement() {
    Instant expiry = NOW.plus(Duration.ofDays(5));
    long d = doc(expiry);
    assertEquals(1, delivery.deliver(library, 20));
    todos.acknowledge(owner, d, expiry, "DUE_SOON");
    policies.save(owner, library, false, 7, 0);
    assertEquals(0, delivery.deliver(library, 20));
    assertEquals(0, todos.list(owner, "all", 0, 20).total());
    policies.save(owner, library, true, 4, 1);
    assertEquals(0, delivery.deliver(library, 20));
    assertEquals(0, todos.list(owner, "all", 0, 20).total());
    policies.save(owner, library, true, 7, 2);
    assertEquals(0, delivery.deliver(library, 20));
    assertEquals(1, receipts());
    assertEquals(1, todos.list(owner, "acknowledged", 0, 20).total());
  }

  @Test
  void ownerTransferHidesOldRecipientAndCreatesNewRecipientEvent() {
    doc(NOW);
    delivery.deliver(library, 20);
    long v =
        jdbc.queryForObject(
            "SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
    governance.transferOwner(owner, library, id(editor), v);
    assertEquals(0, todos.list(owner, "all", 0, 20).total());
    assertEquals(1, delivery.deliver(library, 20));
    assertEquals(2, receipts());
    assertNotNull(todos.list(editor, "pending", 0, 20).items().getFirst().deliveredAt());
  }

  @Test
  void aclRevocationHidesDeliveredTitleAndPreventsNewReceipt() {
    long d = doc(NOW);
    delivery.deliver(library, 20);
    governance.access(owner, d, true, List.of(id(editor)), version(d));
    assertEquals(0, todos.list(owner, "all", 0, 20).total());
    clock.current = NOW.plusSeconds(1);
    assertEquals(0, delivery.deliver(library, 20));
    assertEquals(1, receipts());
  }

  @Test
  void disabledAndPasswordResetOwnerAreSkipped() {
    doc(NOW);
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    assertEquals(0, delivery.deliver(library, 20));
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE username=?", owner);
    assertEquals(0, delivery.deliver(library, 20));
    jdbc.update("UPDATE app_user SET enabled=TRUE WHERE username=?", owner);
    assertEquals(1, delivery.deliver(library, 20));
  }

  @Test
  void contributedSourceRevocationHidesReceiptAndPreventsFurtherDelivery() {
    long source = doc(null), derived = doc(NOW);
    jdbc.update(
        "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        derived,
        library);
    jdbc.update(
        "INSERT INTO"
            + " document_provenance_source(document_id,source_document_id,source_library_id,source_version,dependency_kind)"
            + " VALUES (?,?,?,?,'REQUIRED')",
        derived,
        source,
        library,
        version(source));
    assertEquals(1, delivery.deliver(library, 20));
    governance.access(owner, source, true, List.of(id(editor)), version(source));
    assertEquals(0, todos.list(owner, "all", 0, 20).total());
    assertEquals(0, delivery.deliver(library, 20));
    assertEquals(1, receipts());
  }

  @Test
  void draftFailedParseAndDeletedDocumentsAreExcluded() {
    long d = doc(NOW), failed = doc(NOW), deleted = doc(NOW);
    jdbc.update("UPDATE knowledge_document SET status='DRAFT' WHERE id=?", d);
    jdbc.update("UPDATE knowledge_document SET parse_state='FAILED' WHERE id=?", failed);
    jdbc.update("UPDATE knowledge_document SET deleted_at=CURRENT_TIMESTAMP WHERE id=?", deleted);
    assertEquals(0, delivery.deliver(library, 20));
  }

  @Test
  void archivedLibraryStillReceivesReadOnlyGovernanceReminder() {
    doc(NOW);
    governance.lifecycle(
        owner,
        library,
        "archive",
        jdbc.queryForObject(
            "SELECT version FROM knowledge_library WHERE id=?", Long.class, library));
    assertEquals(1, delivery.deliver(library, 20));
    assertEquals(1, todos.list(owner, "pending", 0, 20).total());
    jdbc.update("UPDATE knowledge_library SET state='DELETED' WHERE id=?", library);
    assertEquals(0, delivery.deliver(library, 20));
  }

  @Test
  void boundedBatchesProgressWithoutStarvingLaterDocuments() {
    for (int i = 0; i < 5; i++) doc(NOW);
    assertEquals(2, delivery.deliver(library, 2));
    assertEquals(2, delivery.deliver(library, 2));
    assertEquals(1, delivery.deliver(library, 2));
    assertEquals(0, delivery.deliver(library, 2));
    assertEquals(5, receipts());
  }

  @Test
  void concurrentWorkersCreateOneReceiptAndOneAudit() throws Exception {
    doc(NOW);
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var futures = new ArrayList<Future<Integer>>();
      for (int i = 0; i < 2; i++)
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  assertTrue(start.await(10, TimeUnit.SECONDS));
                  return delivery.deliver(library, 20);
                }));
      assertTrue(ready.await(10, TimeUnit.SECONDS));
      start.countDown();
      int sum = 0;
      for (var f : futures) sum += f.get(15, TimeUnit.SECONDS);
      assertEquals(1, sum);
    }
    assertEquals(1, receipts());
    assertEquals(1, deliveredAudit());
  }

  @Test
  void auditFailureRollsBackWholeBatchAndRunnerDoesNotSkipFailedLibrary() {
    doc(NOW);
    long failing = doc(NOW);
    doThrow(new IllegalStateException("Simulated delivery audit failure"))
        .when(audit)
        .record("system:governance", "GOVERNANCE_NOTICE_DELIVERED", "DOCUMENT", failing);
    var before = delivery.cursor();
    var selected = new GovernanceDeliveryService.Cursor(library - 1, before.version());
    assertTrue(delivery.advance(before, library - 1));
    var runner = new GovernanceDeliveryRunner(delivery, 1, 20);
    var stuck = delivery.cursor();
    runner.process();
    assertEquals(stuck, delivery.cursor());
    assertEquals(0, receipts());
    assertEquals(0, deliveredAudit());
    reset(audit);
    runner.process();
    assertEquals(library, delivery.cursor().lastLibraryId());
    assertEquals(2, receipts());
  }

  @Test
  void cursorUsesCasAndWrapsWithoutLosingDelivery() {
    doc(NOW);
    var before = delivery.cursor();
    assertTrue(delivery.advance(before, Long.MAX_VALUE));
    assertFalse(delivery.advance(before, 0));
    new GovernanceDeliveryRunner(delivery, 100, 20).process();
    assertEquals(0, delivery.cursor().lastLibraryId());
    new GovernanceDeliveryRunner(delivery, 100, 20).process();
    assertEquals(1, receipts());
  }

  @Test
  void changedExpiryIsNewEventRestoredExpiryReusesOriginal() {
    long d = doc(NOW);
    delivery.deliver(library, 20);
    metadata.saveValidity(owner, d, null, NOW.minusSeconds(1), null, version(d));
    assertEquals(1, delivery.deliver(library, 20));
    metadata.saveValidity(owner, d, null, NOW, null, version(d));
    assertEquals(0, delivery.deliver(library, 20));
    assertEquals(2, receipts());
    assertEquals(NOW, todos.list(owner, "pending", 0, 20).items().getFirst().deliveredAt());
  }
}
