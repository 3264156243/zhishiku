package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.*;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.processing.*;
import cn.zhixu.knowledge.storage.LocalObjectStore;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
    properties = {
      "spring.config.import=",
      "knowledge.bootstrap.password=",
      "knowledge.storage.root=${java.io.tmpdir}/zhixu-test-duplicate-${random.uuid}"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DuplicateImportTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired DocumentImportService imports;
  @Autowired UploadService uploads;
  @Autowired LocalObjectStore storage;
  @Autowired MockMvc mvc;
  String actor;
  long library;
  static final byte[] BYTES = "重复内容不能覆盖原资料".getBytes(StandardCharsets.UTF_8);

  @BeforeEach
  void prepare() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    actor = "dedup_" + UUID.randomUUID().toString().substring(0, 8);
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " (?,'unused',?,'USER')",
        actor,
        actor);
    library = content.createLibrary(actor, "导入重复隔离库", "");
  }

  String sha(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  long documents() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM knowledge_document WHERE library_id=?", Long.class, library);
  }

  long objects() throws Exception {
    try (var files = Files.list(storage.path("0".repeat(32)).getParent())) {
      return files.count();
    }
  }

  MockHttpSession session() {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    return session;
  }

  @Test
  void directTextDuplicateHasStableCodeWithoutOriginalMetadata() throws Exception {
    long document = content.upload(actor, library, "原始名称.txt", BYTES);
    mvc.perform(
            multipart("/api/libraries/" + library + "/documents")
                .file(new MockMultipartFile("file", "另一个名字.md", "text/plain", BYTES))
                .session(session())
                .with(user(actor))
                .with(csrf()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("DUPLICATE_CONTENT"))
        .andExpect(jsonPath("$.documentId").doesNotExist())
        .andExpect(jsonPath("$.title").doesNotExist());
    assertEquals(1, documents());
    assertEquals("原始名称.txt", content.read(actor, document).filename());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_task WHERE document_id=?", Integer.class, document));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='DOCUMENT_IMPORTED'",
            Integer.class,
            actor));
  }

  @Test
  void structuredDuplicateRollsBackItsTemporaryObjectAndTask() throws Exception {
    byte[] pdf = "%PDF-isolated-format-admission".getBytes(StandardCharsets.US_ASCII);
    long first =
        imports.submit(
            actor, library, new MockMultipartFile("file", "原件.pdf", "application/pdf", pdf));
    long before = objects();
    mvc.perform(
            multipart("/api/libraries/" + library + "/documents")
                .file(new MockMultipartFile("file", "异名.pdf", "application/pdf", pdf))
                .session(session())
                .with(user(actor))
                .with(csrf()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("DUPLICATE_CONTENT"));
    assertEquals(before, objects());
    assertEquals(1, documents());
    assertEquals(
        pdf.length,
        jdbc.queryForObject(
            "SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, library));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_task WHERE document_id=?", Integer.class, first));
  }

  @Test
  void duplicateDetectedAfterChunkingCanBeCancelledWithoutExtraDocumentOrReservation()
      throws Exception {
    long originalObjects = objects();
    var first = uploads.begin(actor, library, "第一份.txt", BYTES.length, sha(BYTES));
    var second = uploads.begin(actor, library, "第二份.txt", BYTES.length, sha(BYTES));
    for (var session : List.of(first, second))
      uploads.put(actor, session.id(), 0, sha(BYTES), new ByteArrayInputStream(BYTES));
    long document = uploads.complete(actor, first.id());
    assertThrows(DuplicateContentException.class, () -> uploads.complete(actor, second.id()));
    assertEquals("OPEN", uploads.status(actor, second.id()).state());
    assertEquals(
        BYTES.length,
        jdbc.queryForObject(
            "SELECT reserved_bytes FROM knowledge_library WHERE id=?", Long.class, library));
    uploads.cancel(actor, second.id());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT reserved_bytes FROM knowledge_library WHERE id=?", Long.class, library));
    assertEquals(originalObjects, objects());
    assertEquals(1, documents());
    assertEquals("第一份.txt", content.read(actor, document).filename());
  }

  @Test
  void concurrentSameContentHasOneWinnerAndOneTypedDuplicate() throws Exception {
    var barrier = new CyclicBarrier(2);
    try (var workers = Executors.newFixedThreadPool(2)) {
      List<Callable<Integer>> calls = new ArrayList<>();
      for (String name : List.of("并发一.txt", "并发二.txt"))
        calls.add(
            () -> {
              barrier.await(5, TimeUnit.SECONDS);
              try {
                content.upload(actor, library, name, BYTES);
                return 200;
              } catch (DuplicateContentException duplicate) {
                return duplicate.status;
              }
            });
      var futures = workers.invokeAll(calls, 10, TimeUnit.SECONDS);
      var statuses = List.of(futures.get(0).get(), futures.get(1).get()).stream().sorted().toList();
      assertEquals(List.of(200, 409), statuses);
      assertEquals(1, documents());
    }
  }

  @Test
  void privateLibraryContentDoesNotBlockAnIndependentLibraryImport() throws Exception {
    String other = "private_" + UUID.randomUUID().toString().substring(0, 8);
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " (?,'unused',?,'USER')",
        other,
        other);
    long privateLibrary = content.createLibrary(other, "其他私有库", "");
    content.upload(other, privateLibrary, "另一个库的秘密名称.txt", BYTES);
    var admitted = uploads.begin(actor, library, "本库原件.txt", BYTES.length, sha(BYTES));
    uploads.put(actor, admitted.id(), 0, sha(BYTES), new ByteArrayInputStream(BYTES));
    long document = uploads.complete(actor, admitted.id());
    assertEquals("本库原件.txt", content.read(actor, document).filename());
    assertEquals(1, documents());
    mvc.perform(
            post("/api/libraries/" + privateLibrary + "/uploads")
                .session(session())
                .with(user(actor))
                .with(csrf())
                .contentType("application/json")
                .content(
                    "{\"filename\":\"本库原件.txt\",\"byteSize\":"
                        + BYTES.length
                        + ",\"sha256\":\""
                        + sha(BYTES)
                        + "\"}"))
        .andExpect(status().is4xxClientError())
        .andExpect(jsonPath("$.code").doesNotExist());
  }

  @Test
  void unsafeOfficePackageRollsBackItsOriginalQuotaAndTask() throws Exception {
    long before = objects();
    byte[] bytes;
    try (var buffer = new java.io.ByteArrayOutputStream();
        var zip = new java.util.zip.ZipOutputStream(buffer)) {
      for (String name :
          List.of("[Content_Types].xml", "_rels/.rels", "word/document.xml", "word/unsafe.xml")) {
        zip.putNextEntry(new java.util.zip.ZipEntry(name));
        zip.write(
            (name.equals("word/unsafe.xml")
                    ? "<!DOCTYPE x [<!ENTITY payload SYSTEM"
                          + " 'file:///nonexistent'>]><x>&payload;</x>"
                    : "<root/>")
                .getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
      zip.finish();
      bytes = buffer.toByteArray();
    }
    mvc.perform(
            multipart("/api/libraries/" + library + "/documents")
                .file(new MockMultipartFile("file", "不安全.docx", "application/octet-stream", bytes))
                .session(session())
                .with(user(actor))
                .with(csrf()))
        .andExpect(status().isUnsupportedMediaType());
    assertEquals(before, objects());
    assertEquals(0, documents());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, library));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_task WHERE document_id IN (SELECT id FROM"
                + " knowledge_document WHERE library_id=?)",
            Integer.class,
            library));
  }

  @Test
  void duplicateBeginCreatesNoSessionAndReservesNoCapacity() throws Exception {
    content.upload(actor, library, "已存在.txt", BYTES);
    mvc.perform(
            post("/api/libraries/" + library + "/uploads")
                .session(session())
                .with(user(actor))
                .with(csrf())
                .contentType("application/json")
                .content(
                    "{\"filename\":\"新名字.txt\",\"byteSize\":"
                        + BYTES.length
                        + ",\"sha256\":\""
                        + sha(BYTES)
                        + "\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("DUPLICATE_CONTENT"));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM upload_session WHERE library_id=?", Integer.class, library));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT reserved_bytes FROM knowledge_library WHERE id=?", Long.class, library));
  }
}
