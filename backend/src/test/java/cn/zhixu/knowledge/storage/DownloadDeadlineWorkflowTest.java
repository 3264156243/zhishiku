package cn.zhixu.knowledge.storage;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.content.RevisionService;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@Transactional
class DownloadDeadlineWorkflowTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired GovernanceService governance;
  @Autowired RevisionService revisions;
  @MockitoSpyBean LocalObjectStore storage;
  String owner, editor, objectKey;
  long library, document;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
      var url = connection.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Download deadline checks require dedicated test database");
    }
    var suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "deadline_owner_" + suffix;
    editor = "deadline_editor_" + suffix;
    for (var name : List.of(owner, editor))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,'USER')",
          name,
          name);
    library = content.createLibrary(owner, "下载时间预算" + suffix, "");
    long user = jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, editor);
    content.member(owner, library, user, "EDITOR");
    document =
        content.upload(
            editor,
            library,
            "原件.txt",
            "deadline verified original\n".repeat(15000).getBytes(StandardCharsets.UTF_8));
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

  void invoke(boolean history, DownloadTarget target) throws Exception {
    if (history) revisions.download(owner, document, 1, target);
    else governance.download(owner, document, target);
  }

  long successfulAudits() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_event WHERE resource_id=?"
            + " AND action IN ('DOCUMENT_DOWNLOADED','REVISION_DOWNLOADED')",
        Long.class,
        String.valueOf(document));
  }

  void expiresAfterVerification(boolean history) throws Exception {
    var time = new AtomicLong();
    var began = new AtomicBoolean();
    doAnswer(
            call -> {
              var body = call.callRealMethod();
              time.set(
                  10); // Real integrity verification completed, then the shared budget expires.
              return body;
            })
        .when(storage)
        .openVerified(eq(objectKey), anyLong(), anyString());
    try (var budget = DownloadBudget.start(Duration.ofNanos(10), time::get)) {
      assertEquals(
          504,
          assertThrows(
                  ApiException.class,
                  () ->
                      invoke(
                          history,
                          (name, length) -> {
                            began.set(true);
                            return OutputStream.nullOutputStream();
                          }))
              .status);
    }
    assertFalse(began.get());
    assertEquals(0, successfulAudits());
  }

  void expiresDuringOutput(boolean history) throws Exception {
    var time = new AtomicLong();
    var bytesWritten = new AtomicLong();
    var flushed = new AtomicBoolean();
    try (var budget = DownloadBudget.start(Duration.ofNanos(10), time::get)) {
      assertThrows(
          IOException.class,
          () ->
              invoke(
                  history,
                  (name, length) ->
                      new OutputStream() {
                        @Override
                        public void write(int value) {
                          fail("Use bounded block writes");
                        }

                        @Override
                        public void write(byte[] data, int offset, int count) {
                          bytesWritten.addAndGet(count);
                          time.set(10);
                        }

                        @Override
                        public void flush() {
                          flushed.set(true);
                        }
                      }));
    }
    assertEquals(65536, bytesWritten.get());
    assertFalse(flushed.get());
    assertEquals(0, successfulAudits());
  }

  @Test
  void currentExpiryBeforeResponseNeverWritesOrRecordsSuccess() throws Exception {
    expiresAfterVerification(false);
  }

  @Test
  void historyExpiryBeforeResponseNeverWritesOrRecordsSuccess() throws Exception {
    expiresAfterVerification(true);
  }

  @Test
  void currentExpiryDuringOutputStopsFurtherWritesAndHasNoSuccessAudit() throws Exception {
    expiresDuringOutput(false);
  }

  @Test
  void historyExpiryDuringOutputStopsFurtherWritesAndHasNoSuccessAudit() throws Exception {
    expiresDuringOutput(true);
  }
}
