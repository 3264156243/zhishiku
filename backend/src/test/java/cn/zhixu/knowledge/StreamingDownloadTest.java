package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.content.RevisionService;
import cn.zhixu.knowledge.storage.LocalObjectStore;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@Transactional
class StreamingDownloadTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired GovernanceService governance;
  @Autowired RevisionService revisions;
  @Autowired LocalObjectStore storage;
  String owner, editor, reader, objectKey;
  long library, document;
  byte[] expected;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
      var url = connection.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Download checks require dedicated test database");
    }
    var suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "stream_owner_" + suffix;
    editor = "stream_editor_" + suffix;
    reader = "stream_reader_" + suffix;
    for (var name : List.of(owner, editor, reader))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,'USER')",
          name,
          name);
    library = content.createLibrary(owner, "流式下载" + suffix, "");
    content.member(owner, library, id(editor), "EDITOR");
    content.member(owner, library, id(reader), "READER");
    expected = "download bounded buffer UTF8 中文\n".repeat(12000).getBytes(StandardCharsets.UTF_8);
    document = content.upload(editor, library, "原件.txt", expected);
    objectKey =
        jdbc.queryForObject(
            "SELECT object_key FROM knowledge_document WHERE id=?", String.class, document);
    assertNotNull(objectKey);
    content.transition(editor, document, 0, "submit");
    content.transition(owner, document, 1, "approve");
  }

  @AfterEach
  void cleanup() {
    if (objectKey != null) storage.remove(objectKey);
  }

  long id(String name) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
  }

  long successes(String action) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_event WHERE resource_type='DOCUMENT' AND resource_id=? AND"
            + " action=?",
        Long.class,
        String.valueOf(document),
        action);
  }

  @Test
  void objectDownloadWritesBoundedChunksAndAuditOnlyAfterFlush() throws Exception {
    var output = new ByteArrayOutputStream();
    var flushed = new AtomicBoolean();
    governance.download(
        owner,
        document,
        (filename, length) -> {
          assertEquals("原件.txt", filename);
          assertEquals(expected.length, length);
          assertEquals(0, successes("DOCUMENT_DOWNLOADED"));
          return new OutputStream() {
            @Override
            public void write(int value) {
              fail("Must use bounded block writes");
            }

            @Override
            public void write(byte[] data, int offset, int count) {
              assertTrue(count <= 65536);
              output.write(data, offset, count);
              assertEquals(0, successes("DOCUMENT_DOWNLOADED"));
            }

            @Override
            public void flush() {
              flushed.set(true);
            }

            @Override
            public void close() {
              fail("Response stream belongs to servlet container");
            }
          };
        });
    assertTrue(flushed.get());
    assertArrayEquals(expected, output.toByteArray());
    assertEquals(1, successes("DOCUMENT_DOWNLOADED"));
  }

  @Test
  void historyDownloadStreamsTheSameVerifiedOriginal() throws Exception {
    var output = new ByteArrayOutputStream();
    revisions.download(
        owner,
        document,
        1,
        (filename, length) -> {
          assertEquals(expected.length, length);
          return output;
        });
    assertArrayEquals(expected, output.toByteArray());
    assertEquals(1, successes("REVISION_DOWNLOADED"));
  }

  @Test
  void corruptedObjectIsRejectedBeforeResponseBegins() throws Exception {
    var changed = expected.clone();
    changed[0] ^= 1;
    Files.write(storage.path(objectKey), changed);
    var began = new AtomicBoolean();
    var failure =
        assertThrows(
            ApiException.class,
            () ->
                governance.download(
                    owner,
                    document,
                    (filename, length) -> {
                      began.set(true);
                      return OutputStream.nullOutputStream();
                    }));
    assertEquals(503, failure.status);
    assertFalse(began.get());
    assertEquals(0, successes("DOCUMENT_DOWNLOADED"));
  }

  @Test
  void missingOrTruncatedObjectIsRejectedBeforeResponseBegins() throws Exception {
    Files.write(storage.path(objectKey), new byte[] {1});
    assertEquals(
        503,
        assertThrows(
                ApiException.class,
                () ->
                    governance.download(
                        owner,
                        document,
                        (filename, length) -> {
                          fail("Must not begin a broken response");
                          return OutputStream.nullOutputStream();
                        }))
            .status);
    Files.delete(storage.path(objectKey));
    assertEquals(
        503,
        assertThrows(
                ApiException.class,
                () ->
                    revisions.download(
                        owner,
                        document,
                        1,
                        (filename, length) -> {
                          fail("Must not begin a broken response");
                          return OutputStream.nullOutputStream();
                        }))
            .status);
    assertEquals(0, successes("DOCUMENT_DOWNLOADED"));
    assertEquals(0, successes("REVISION_DOWNLOADED"));
  }

  @Test
  void downloadPermissionIsCheckedBeforeAnyOutput() throws Exception {
    jdbc.update(
        "UPDATE library_member SET can_download=FALSE WHERE library_id=? AND user_id=?",
        library,
        id(reader));
    assertEquals(
        403,
        assertThrows(
                ApiException.class,
                () ->
                    governance.download(
                        reader,
                        document,
                        (filename, length) -> {
                          fail("Denied download must not open response");
                          return OutputStream.nullOutputStream();
                        }))
            .status);
    assertEquals(
        403,
        assertThrows(
                ApiException.class,
                () ->
                    revisions.download(
                        reader,
                        document,
                        1,
                        (filename, length) -> {
                          fail("Denied history must not open response");
                          return OutputStream.nullOutputStream();
                        }))
            .status);
  }

  @Test
  void disconnectedClientDoesNotProduceSuccessfulDownloadAudit() throws Exception {
    assertThrows(
        IOException.class,
        () ->
            governance.download(
                owner,
                document,
                (filename, length) ->
                    new OutputStream() {
                      @Override
                      public void write(int value) throws IOException {
                        throw new IOException("Disconnected");
                      }

                      @Override
                      public void write(byte[] data, int offset, int count) throws IOException {
                        throw new IOException("Disconnected");
                      }
                    }));
    assertEquals(0, successes("DOCUMENT_DOWNLOADED"));
  }

  @Test
  void flushFailureDoesNotProduceSuccessfulHistoryAudit() throws Exception {
    assertThrows(
        IOException.class,
        () ->
            revisions.download(
                owner,
                document,
                1,
                (filename, length) ->
                    new OutputStream() {
                      @Override
                      public void write(int value) {}

                      @Override
                      public void write(byte[] data, int offset, int count) {}

                      @Override
                      public void flush() throws IOException {
                        throw new IOException("Disconnected on flush");
                      }
                    }));
    assertEquals(0, successes("REVISION_DOWNLOADED"));
  }

  @Test
  void inlineOriginalIsVerifiedAndStillDownloads() throws Exception {
    jdbc.update(
        "UPDATE library_member SET can_download=TRUE WHERE library_id=? AND user_id=?",
        library,
        id(editor));
    var inline = "小文件原件".getBytes(StandardCharsets.UTF_8);
    long small = content.upload(editor, library, "小文件.txt", inline);
    var output = new ByteArrayOutputStream();
    governance.download(
        editor,
        small,
        (filename, length) -> {
          assertEquals(inline.length, length);
          return output;
        });
    assertArrayEquals(inline, output.toByteArray());
    jdbc.update(
        "UPDATE knowledge_document SET original_data=? WHERE id=?",
        "损坏".getBytes(StandardCharsets.UTF_8),
        small);
    assertEquals(
        503,
        assertThrows(
                ApiException.class,
                () ->
                    governance.download(
                        editor,
                        small,
                        (filename, length) -> {
                          fail("Broken inline original must not begin response");
                          return OutputStream.nullOutputStream();
                        }))
            .status);
  }
}
