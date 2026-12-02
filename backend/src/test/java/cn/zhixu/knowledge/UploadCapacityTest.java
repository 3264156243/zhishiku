package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.processing.DocumentImportService;
import cn.zhixu.knowledge.processing.UploadService;
import cn.zhixu.knowledge.storage.LocalObjectStore;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.multipart.MultipartFile;

@SpringBootTest(
    properties = {
      "spring.config.import=",
      "knowledge.bootstrap.password=",
      "knowledge.storage.root=${java.io.tmpdir}/zhixu-test-capacity-${random.uuid}"
    })
@ActiveProfiles("test")
class UploadCapacityTest {
  private static final int CHUNK = 4 * 1024 * 1024;
  private static final long MAX_FILE = 100L * 1024 * 1024;
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired GovernanceService governance;
  @Autowired UploadService uploads;
  @Autowired DocumentImportService imports;
  @Autowired LocalObjectStore storage;
  @Autowired PasswordEncoder encoder;
  private String actor;
  private long library;
  private long user;

  @BeforeEach
  void prepare() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?")) {
        throw new IllegalStateException("Capacity tests require an isolated database");
      }
    }
    actor = "capacity_" + UUID.randomUUID().toString().replace("-", "");
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " (?,?,?,'USER')",
        actor,
        encoder.encode("Capacity-Fixture-Only-2026!"),
        actor);
    user = jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
    library = content.createLibrary(actor, "容量边界专项", "隔离测试");
  }

  @AfterEach
  void removeFixtures() throws Exception {
    if (library == 0) return;
    Set<String> tables;
    try (var connection = jdbc.getDataSource().getConnection();
        var metadata = connection.getMetaData().getTables(null, null, "%", null)) {
      tables = new java.util.HashSet<>();
      while (metadata.next())
        tables.add(metadata.getString("TABLE_NAME").toLowerCase(java.util.Locale.ROOT));
    }
    String documents = " IN (SELECT id FROM knowledge_document WHERE library_id=?)";
    if (tables.contains("document_metadata_history"))
      jdbc.update("DELETE FROM document_metadata_history WHERE document_id" + documents, library);
    if (tables.contains("document_search_chunk"))
      jdbc.update("DELETE FROM document_search_chunk WHERE document_id" + documents, library);
    for (String table :
        List.of(
            "document_tag",
            "document_text_chunk",
            "revision_text_chunk",
            "document_revision",
            "document_acl",
            "document_task")) {
      jdbc.update("DELETE FROM " + table + " WHERE document_id" + documents, library);
    }
    jdbc.update(
        "DELETE FROM upload_chunk WHERE session_id IN (SELECT id FROM upload_session WHERE"
            + " library_id=?)",
        library);
    jdbc.update("DELETE FROM upload_session WHERE library_id=?", library);
    jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", library);
    jdbc.update("DELETE FROM library_tag WHERE library_id=?", library);
    jdbc.update("DELETE FROM library_folder WHERE library_id=?", library);
    jdbc.update("DELETE FROM library_member WHERE library_id=?", library);
    jdbc.update("DELETE FROM knowledge_library WHERE id=?", library);
    jdbc.update("DELETE FROM audit_event WHERE actor=?", actor);
    jdbc.update("DELETE FROM password_history WHERE user_id=?", user);
    jdbc.update("DELETE FROM app_user WHERE id=?", user);
    Path folder = storage.path("0".repeat(32)).getParent().toAbsolutePath().normalize();
    Path temporary = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
    if (!folder.getParent().equals(temporary)
        || !folder.getFileName().toString().startsWith("zhixu-test-"))
      throw new IllegalStateException(
          "Refusing to remove objects outside isolated temporary storage");
    try (var files = Files.list(folder)) {
      for (Path file : files.toList()) {
        if (file.getFileName().toString().matches("[a-f0-9]{32}([.]part)?"))
          Files.deleteIfExists(file);
      }
    }
  }

  private String sha(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private String repeatedSha(long size, boolean pdf) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    try (var input = repeated(size, pdf)) {
      byte[] block = new byte[65536];
      for (int read; (read = input.read(block)) != -1; ) digest.update(block, 0, read);
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private InputStream repeated(long size, boolean pdf) {
    byte[] header = "%PDF-capacity-fixture\n".getBytes(StandardCharsets.US_ASCII);
    return new InputStream() {
      long position;

      @Override
      public int read() {
        if (position >= size) return -1;
        int value = pdf && position < header.length ? header[(int) position] & 255 : 'A';
        position++;
        return value;
      }

      @Override
      public int read(byte[] bytes, int offset, int length) {
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length == 0) return 0;
        if (position >= size) return -1;
        int count = (int) Math.min(length, size - position);
        Arrays.fill(bytes, offset, offset + count, (byte) 'A');
        if (pdf && position < header.length) {
          int prefix = (int) Math.min(count, header.length - position);
          System.arraycopy(header, (int) position, bytes, offset, prefix);
        }
        position += count;
        return count;
      }
    };
  }

  private MultipartFile streamedFile(long declared, long actual, AtomicInteger opened) {
    return new MultipartFile() {
      @Override
      public String getName() {
        return "file";
      }

      @Override
      public String getOriginalFilename() {
        return "容量边界.pdf";
      }

      @Override
      public String getContentType() {
        return "application/pdf";
      }

      @Override
      public boolean isEmpty() {
        return declared == 0;
      }

      @Override
      public long getSize() {
        return declared;
      }

      @Override
      public byte[] getBytes() {
        throw new AssertionError("Structured files must be streamed");
      }

      @Override
      public InputStream getInputStream() {
        opened.incrementAndGet();
        return repeated(actual, true);
      }

      @Override
      public void transferTo(java.io.File file) {
        throw new AssertionError("Unexpected whole-file transfer");
      }
    };
  }

  private long reserved() {
    return jdbc.queryForObject(
        "SELECT reserved_bytes FROM knowledge_library WHERE id=?", Long.class, library);
  }

  private long used() {
    return jdbc.queryForObject(
        "SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, library);
  }

  private long objects() throws IOException {
    try (var files = Files.list(storage.path("0".repeat(32)).getParent())) {
      return files.count();
    }
  }

  private void put(UploadService.Session session, int number, byte[] bytes) throws Exception {
    uploads.put(actor, session.id(), number, sha(bytes), new java.io.ByteArrayInputStream(bytes));
  }

  @Test
  void exactHundredMiBReservationUsesTwentyFiveDefaultChunks() throws Exception {
    var session = uploads.begin(actor, library, "最大文件.pdf", MAX_FILE, "a".repeat(64));
    assertEquals(CHUNK, session.chunkSize());
    assertEquals(25, session.chunkCount());
    assertEquals(MAX_FILE, reserved());
    uploads.cancel(actor, session.id());
    assertEquals(0, reserved());
  }

  @Test
  void oversizedReservationLeavesNoSessionOrCapacity() {
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () -> uploads.begin(actor, library, "超限.pdf", MAX_FILE + 1, "a".repeat(64)))
            .status);
    assertEquals(0, reserved());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM upload_session WHERE library_id=?", Long.class, library));
  }

  @Test
  void exactHundredMiBStructuredImportUsesStreamAndPrivateObject() throws Exception {
    var opened = new AtomicInteger();
    long document = imports.submit(actor, library, streamedFile(MAX_FILE, MAX_FILE, opened));
    assertEquals(1, opened.get());
    assertEquals(MAX_FILE, used());
    assertEquals(
        MAX_FILE,
        jdbc.queryForObject(
            "SELECT byte_size FROM knowledge_document WHERE id=?", Long.class, document));
    String key =
        jdbc.queryForObject(
            "SELECT object_key FROM knowledge_document WHERE id=?", String.class, document);
    assertEquals(MAX_FILE, Files.size(storage.path(key)));
    assertEquals(
        repeatedSha(MAX_FILE, true),
        jdbc.queryForObject(
            "SELECT sha256 FROM knowledge_document WHERE id=?", String.class, document));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT OCTET_LENGTH(original_data) FROM knowledge_document WHERE id=?",
            Long.class,
            document));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_task WHERE document_id=?", Long.class, document));
  }

  @Test
  void declaredOversizedStructuredImportIsRejectedBeforeOpeningStream() throws Exception {
    jdbc.update("UPDATE knowledge_library SET quota_bytes=? WHERE id=?", MAX_FILE * 2, library);
    var opened = new AtomicInteger();
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () ->
                    imports.submit(
                        actor, library, streamedFile(MAX_FILE + 1, MAX_FILE + 1, opened)))
            .status);
    assertEquals(0, opened.get());
    assertEquals(0, objects());
    assertEquals(0, used());
  }

  @Test
  void actualOversizedStructuredStreamRollsBackWithoutObjects() throws Exception {
    var opened = new AtomicInteger();
    assertEquals(
        413,
        assertThrows(
                ApiException.class,
                () -> imports.submit(actor, library, streamedFile(1, MAX_FILE + 1, opened)))
            .status);
    assertEquals(1, opened.get());
    assertEquals(0, objects());
    assertEquals(0, used());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_document WHERE library_id=?", Long.class, library));
  }

  @Test
  void fourMiBPlusOneRejectsOversizedTailAndShortFullChunk() throws Exception {
    long size = CHUNK + 1L;
    var session = uploads.begin(actor, library, "尾片边界.txt", size, repeatedSha(size, false));
    assertEquals(2, session.chunkCount());
    assertEquals(
        413,
        assertThrows(
                ApiException.class,
                () ->
                    uploads.put(
                        actor,
                        session.id(),
                        1,
                        "a".repeat(64),
                        new java.io.ByteArrayInputStream(new byte[] {65, 65})))
            .status);
    assertTrue(uploads.status(actor, session.id()).received().isEmpty());
    byte[] shortChunk = new byte[CHUNK - 1];
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () ->
                    uploads.put(
                        actor,
                        session.id(),
                        0,
                        sha(shortChunk),
                        new java.io.ByteArrayInputStream(shortChunk)))
            .status);
    assertTrue(uploads.status(actor, session.id()).received().isEmpty());
    assertEquals(0, objects());
  }

  @Test
  void fullFourMiBChunkAndSingleByteTailPersistExactText() throws Exception {
    long size = CHUNK + 1L;
    var session = uploads.begin(actor, library, "完整尾片.txt", size, repeatedSha(size, false));
    byte[] first = new byte[CHUNK];
    Arrays.fill(first, (byte) 'A');
    put(session, 0, first);
    put(session, 1, new byte[] {65});
    long document = uploads.complete(actor, session.id());
    assertEquals(document, uploads.complete(actor, session.id()));
    assertEquals(0, reserved());
    assertEquals(size, used());
    assertEquals(size, content.read(actor, document).content().length());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM upload_chunk WHERE session_id=?", Long.class, session.id()));
  }

  @Test
  void exactChunkBoundaryHasOneReceiptAndDuplicateChunkNoExtraObject() throws Exception {
    var session = uploads.begin(actor, library, "整片.txt", CHUNK, repeatedSha(CHUNK, false));
    assertEquals(1, session.chunkCount());
    byte[] bytes = new byte[CHUNK];
    Arrays.fill(bytes, (byte) 'A');
    put(session, 0, bytes);
    long count = objects();
    put(session, 0, bytes);
    assertEquals(count, objects());
    assertEquals(List.of(0), uploads.status(actor, session.id()).received());
    uploads.cancel(actor, session.id());
    assertEquals(0, reserved());
    assertEquals(0, objects());
  }

  @Test
  void concurrentReservationsCannotExceedSixMiBQuota() throws Exception {
    jdbc.update("UPDATE knowledge_library SET quota_bytes=? WHERE id=?", 6L * 1024 * 1024, library);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var results =
          executor.invokeAll(
              List.<Callable<Integer>>of(
                  () -> {
                    try {
                      uploads.begin(actor, library, "并发甲.txt", CHUNK, "a".repeat(64));
                      return 200;
                    } catch (ApiException failure) {
                      return failure.status;
                    }
                  },
                  () -> {
                    try {
                      uploads.begin(actor, library, "并发乙.txt", CHUNK, "b".repeat(64));
                      return 200;
                    } catch (ApiException failure) {
                      return failure.status;
                    }
                  }));
      assertEquals(
          List.of(200, 409),
          List.of(results.get(0).get(), results.get(1).get()).stream().sorted().toList());
    }
    assertEquals(CHUNK, reserved());
    for (var session : uploads.list(actor, library)) uploads.cancel(actor, session.id());
    assertEquals(0, reserved());
  }

  @Test
  void concurrentCompletionCreatesOneDocumentAndOneCapacityCharge() throws Exception {
    jdbc.update("UPDATE knowledge_library SET document_limit=1 WHERE id=?", library);
    byte[] bytes = "并发合并".repeat(100).getBytes(StandardCharsets.UTF_8);
    var session = uploads.begin(actor, library, "并发合并.txt", bytes.length, sha(bytes));
    assertEquals(1, governance.capacity(actor, library).reservedDocuments());
    put(session, 0, bytes);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var results =
          executor.invokeAll(
              List.<Callable<Long>>of(
                  () -> uploads.complete(actor, session.id()),
                  () -> uploads.complete(actor, session.id())));
      assertEquals(results.get(0).get(), results.get(1).get());
    }
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_document WHERE library_id=?", Long.class, library));
    assertEquals(bytes.length, used());
    assertEquals(0, reserved());
    var capacity = governance.capacity(actor, library);
    assertEquals(1, capacity.usedDocuments());
    assertEquals(0, capacity.reservedDocuments());
    assertEquals(0L, capacity.availableDocuments());
    assertEquals(
        List.of("SUCCEEDED"),
        jdbc.queryForList(
            "SELECT state FROM document_task WHERE document_id IN (SELECT id FROM knowledge_document WHERE library_id=?)",
            String.class,
            library));
  }

  @Test
  void slotPreventsConcurrentReservationAndDirectImportFromBothWriting() throws Exception {
    jdbc.update("UPDATE knowledge_library SET document_limit=1 WHERE id=?", library);
    byte[] bytes = "# 资料数量配额".getBytes(StandardCharsets.UTF_8);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var results =
          executor.invokeAll(
              List.<Callable<Integer>>of(
                  () -> {
                    try {
                      uploads.begin(actor, library, "预留.md", bytes.length, sha(bytes));
                      return 200;
                    } catch (ApiException error) {
                      return error.status;
                    }
                  },
                  () -> {
                    try {
                      content.upload(actor, library, "直接导入.md", bytes);
                      return 200;
                    } catch (ApiException error) {
                      return error.status;
                    }
                  }));
      assertEquals(
          List.of(200, 409),
          List.of(results.get(0).get(), results.get(1).get()).stream().sorted().toList());
    }
    var capacity = governance.capacity(actor, library);
    assertEquals(1, capacity.usedDocuments() + capacity.reservedDocuments());
    assertEquals(0L, capacity.availableDocuments());
  }

  @Test
  void failedStructuredMergeRestoresSlotAndBytesUntilCancellation() throws Exception {
    jdbc.update("UPDATE knowledge_library SET document_limit=1 WHERE id=?", library);
    byte[] bytes = "内容与所选格式不符".getBytes(StandardCharsets.UTF_8);
    var session = uploads.begin(actor, library, "格式错误.pdf", bytes.length, sha(bytes));
    put(session, 0, bytes);
    assertEquals(
        415, assertThrows(ApiException.class, () -> uploads.complete(actor, session.id())).status);
    assertEquals("OPEN", uploads.status(actor, session.id()).state());
    assertEquals(1, governance.capacity(actor, library).reservedDocuments());
    assertEquals(bytes.length, reserved());
    uploads.cancel(actor, session.id());
    assertEquals(0, reserved());
    assertEquals(1L, governance.capacity(actor, library).availableDocuments());
  }

  @Test
  void failedFullHashRetainsReservationUntilExplicitCancellation() throws Exception {
    byte[] bytes = "完整校验失败".repeat(100).getBytes(StandardCharsets.UTF_8);
    var session = uploads.begin(actor, library, "坏校验.txt", bytes.length, "0".repeat(64));
    put(session, 0, bytes);
    assertEquals(
        409, assertThrows(ApiException.class, () -> uploads.complete(actor, session.id())).status);
    assertEquals("OPEN", uploads.status(actor, session.id()).state());
    assertEquals(bytes.length, reserved());
    assertEquals(1, objects());
    assertEquals(0, used());
    uploads.cancel(actor, session.id());
    uploads.cancel(actor, session.id());
    assertEquals(0, reserved());
    assertEquals(0, objects());
  }

  @Test
  void interruptedChunkCreatesNoReceiptAndCancellationReleasesReservation() throws Exception {
    var session = uploads.begin(actor, library, "中断.txt", CHUNK, "a".repeat(64));
    InputStream failed =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw new IOException("Fixture interruption");
          }
        };
    assertEquals(
        503,
        assertThrows(
                ApiException.class,
                () -> uploads.put(actor, session.id(), 0, "a".repeat(64), failed))
            .status);
    assertTrue(uploads.status(actor, session.id()).received().isEmpty());
    assertEquals(0, objects());
    uploads.cancel(actor, session.id());
    assertEquals(0, reserved());
  }

  @Test
  void tenActiveSessionLimitIsReleasedByCancellation() {
    for (int index = 0; index < 10; index++)
      uploads.begin(actor, library, "会话" + index + ".txt", 1, String.format("%064x", index + 1));
    assertEquals(
        409,
        assertThrows(
                ApiException.class,
                () -> uploads.begin(actor, library, "第十一份.txt", 1, "f".repeat(64)))
            .status);
    uploads.cancel(actor, uploads.list(actor, library).getFirst().id());
    uploads.begin(actor, library, "释放后.txt", 1, "e".repeat(64));
    assertEquals(10, uploads.list(actor, library).size());
    assertEquals(10, reserved());
  }

  @Test
  void twoBatchesOfTenSmallFilesLeaveNoReservations() throws Exception {
    long expected = 0;
    for (int batch = 0; batch < 2; batch++) {
      for (int index = 0; index < 10; index++) {
        byte[] bytes = ("批次" + batch + "资料" + index).getBytes(StandardCharsets.UTF_8);
        expected += bytes.length;
        var session =
            uploads.begin(
                actor, library, "批次" + batch + "资料" + index + ".txt", bytes.length, sha(bytes));
        put(session, 0, bytes);
        uploads.complete(actor, session.id());
      }
    }
    assertEquals(
        20,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_document WHERE library_id=?", Long.class, library));
    assertEquals(expected, used());
    assertEquals(0, reserved());
    assertTrue(uploads.list(actor, library).isEmpty());
  }

  @Test
  void expiredHundredMiBReservationReleasesPartialChunk() throws Exception {
    var session = uploads.begin(actor, library, "过期边界.pdf", MAX_FILE, "a".repeat(64));
    byte[] bytes = new byte[CHUNK];
    Arrays.fill(bytes, (byte) 'A');
    put(session, 0, bytes);
    jdbc.update(
        "UPDATE upload_session SET expires_at=? WHERE id=?",
        Timestamp.from(Instant.now().minusSeconds(1)),
        session.id());
    uploads.expire(session.id());
    assertEquals("EXPIRED", uploads.status(actor, session.id()).state());
    assertEquals(0, reserved());
    assertEquals(0, objects());
  }
}
