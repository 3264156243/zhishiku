package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.content.RevisionService;
import cn.zhixu.knowledge.storage.DownloadTarget;
import cn.zhixu.knowledge.storage.LocalObjectStore;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
class DownloadAuthorizationConcurrencyTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired GovernanceService governance;
  @Autowired RevisionService revisions;
  @Autowired PlatformTransactionManager transactions;
  @MockitoSpyBean ContentRepository repository;
  @MockitoSpyBean LocalObjectStore storage;
  long library, document;
  String owner, editor, objectKey;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
      var url = connection.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException(
            "Concurrent download checks require dedicated test database");
    }
    var suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "download_owner_" + suffix;
    editor = "download_editor_" + suffix;
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              for (var name : List.of(owner, editor))
                jdbc.update(
                    "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
                        + " (?,'unused',?,'USER')",
                    name,
                    name);
              library = content.createLibrary(owner, "下载撤权并发" + suffix, "");
              content.member(owner, library, id(editor), "EDITOR");
              document =
                  content.upload(
                      editor,
                      library,
                      "下载权限.txt",
                      "download permission fixture\n"
                          .repeat(12000)
                          .getBytes(StandardCharsets.UTF_8));
              objectKey =
                  jdbc.queryForObject(
                      "SELECT object_key FROM knowledge_document WHERE id=?",
                      String.class,
                      document);
              content.transition(editor, document, 0, "submit");
              content.transition(owner, document, 1, "approve");
            });
  }

  @AfterEach
  void cleanup() {
    if (document != 0) {
      for (var table :
          List.of(
              "document_metadata_history",
              "governance_todo_acknowledgement",
              "document_metadata",
              "document_search_chunk",
              "document_tag",
              "document_text_chunk",
              "revision_text_chunk",
              "document_revision",
              "document_acl",
              "document_task"))
        jdbc.update("DELETE FROM " + table + " WHERE document_id=?", document);
      jdbc.update("DELETE FROM knowledge_document WHERE id=?", document);
    }
    if (library != 0) {
      jdbc.update("DELETE FROM library_member WHERE library_id=?", library);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", library);
    }
    for (var name : List.of(owner, editor)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", name);
      jdbc.update("DELETE FROM app_user WHERE username=?", name);
    }
    if (objectKey != null) storage.remove(objectKey);
  }

  long id(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  void invoke(boolean history, DownloadTarget target) throws Exception {
    if (history) revisions.download(owner, document, 1, target);
    else governance.download(owner, document, target);
  }

  void denyAfterLockWait(boolean history, boolean acl) throws Exception {
    var firstRead = new CountDownLatch(1);
    var downloading = new AtomicReference<Thread>();
    var began = new AtomicBoolean();
    doAnswer(
            call -> {
              var result = call.callRealMethod();
              if (Thread.currentThread() == downloading.get()) firstRead.countDown();
              return result;
            })
        .when(repository)
        .metadata(document);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var future =
          new TransactionTemplate(transactions)
              .execute(
                  status -> {
                    repository.lock(library);
                    var request =
                        executor.submit(
                            () -> {
                              downloading.set(Thread.currentThread());
                              return assertThrows(
                                      ApiException.class,
                                      () ->
                                          invoke(
                                              history,
                                              (filename, length) -> {
                                                began.set(true);
                                                return OutputStream.nullOutputStream();
                                              }))
                                  .status;
                            });
                    try {
                      assertTrue(firstRead.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException failure) {
                      Thread.currentThread().interrupt();
                      throw new IllegalStateException(failure);
                    }
                    assertFalse(
                        request.isDone(), "Download must remain behind the real library row lock");
                    if (acl)
                      jdbc.update(
                          "UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
                    else
                      jdbc.update(
                          "UPDATE library_member SET can_download=FALSE WHERE library_id=? AND"
                              + " user_id=?",
                          library,
                          id(owner));
                    return request;
                  });
      assertNotNull(future);
      assertEquals(acl ? 404 : 403, future.get(10, TimeUnit.SECONDS));
      assertFalse(began.get());
    }
  }

  @Test
  void currentDownloadSeesCanDownloadRevokedWhileWaitingForLibraryLock() throws Exception {
    denyAfterLockWait(false, false);
  }

  @Test
  void historyDownloadSeesCanDownloadRevokedWhileWaitingForLibraryLock() throws Exception {
    denyAfterLockWait(true, false);
  }

  @Test
  void currentDownloadSeesAclRevokedWhileWaitingForLibraryLock() throws Exception {
    denyAfterLockWait(false, true);
  }

  @Test
  void historyDownloadSeesAclRevokedWhileWaitingForLibraryLock() throws Exception {
    denyAfterLockWait(true, true);
  }

  void changeAccountAfterVerification(boolean history, boolean password) throws Exception {
    var verified = new AtomicBoolean();
    doAnswer(
            call -> {
              var body = call.callRealMethod();
              var transaction = new TransactionTemplate(transactions);
              transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
              transaction.executeWithoutResult(
                  status ->
                      jdbc.update(
                          password
                              ? "UPDATE app_user SET must_change_password=TRUE WHERE username=?"
                              : "UPDATE app_user SET enabled=FALSE WHERE username=?",
                          owner));
              verified.set(true);
              return body;
            })
        .when(storage)
        .openVerified(eq(objectKey), anyLong(), anyString());
    var began = new AtomicBoolean();
    var failure =
        assertThrows(
            ApiException.class,
            () ->
                invoke(
                    history,
                    (filename, length) -> {
                      began.set(true);
                      return OutputStream.nullOutputStream();
                    }));
    assertTrue(verified.get());
    assertFalse(began.get());
    assertEquals(password ? 403 : 401, failure.status);
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action IN"
                + " ('DOCUMENT_DOWNLOADED','REVISION_DOWNLOADED')",
            Long.class,
            owner));
  }

  @Test
  void currentDownloadRechecksDisabledAccountAfterOriginalVerification() throws Exception {
    changeAccountAfterVerification(false, false);
  }

  @Test
  void historyDownloadRechecksDisabledAccountAfterOriginalVerification() throws Exception {
    changeAccountAfterVerification(true, false);
  }

  @Test
  void currentDownloadRechecksForcedPasswordChangeAfterOriginalVerification() throws Exception {
    changeAccountAfterVerification(false, true);
  }

  @Test
  void historyDownloadRechecksForcedPasswordChangeAfterOriginalVerification() throws Exception {
    changeAccountAfterVerification(true, true);
  }

  @Test
  void forcedPasswordChangeRejectsBothDownloadEntryPointsBeforeSourceVerification()
      throws Exception {
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    for (boolean history : List.of(false, true)) {
      assertEquals(
          403,
          assertThrows(
                  ApiException.class,
                  () ->
                      invoke(
                          history,
                          (filename, length) -> {
                            fail("Must not start a response while password reset is pending");
                            return OutputStream.nullOutputStream();
                          }))
              .status);
    }
    org.mockito.Mockito.verify(storage, org.mockito.Mockito.never())
        .openVerified(anyString(), anyLong(), anyString());
  }
}
