package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.content.DocumentPurgeService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.processing.*;
import java.util.UUID;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;

class WebCaptureIdempotencyTest extends WebCaptureTest {
  static final String URL = "https://capture.example/article";
  @Autowired GovernanceService governance;
  @Autowired DocumentPurgeService purges;

  WebCaptureService.Result capture(String key) {
    return captures.capture("capture_editor", library, URL, key);
  }

  @Test
  void repeatedSuccessReturnsTheSameImmutableResultWithoutDnsOrDuplicateAudit() throws Exception {
    String key = UUID.randomUUID().toString();
    var first = capture(key);
    var repeated = capture(key.toUpperCase());
    assertFalse(first.replayed());
    assertTrue(repeated.replayed());
    assertEquals(first.documentId(), repeated.documentId());
    assertEquals(first.title(), repeated.title());
    assertEquals(first.capturedAt(), repeated.capturedAt());
    assertEquals(first.finalUrl(), repeated.finalUrl());
    assertEquals(1, documents());
    verify(client, times(1)).resolve(anyString(), anyLong());
    verify(client, times(1)).get(any(), any(), anyLong());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor='capture_editor' AND"
                + " action='WEB_PAGE_CAPTURED'",
            Integer.class));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM web_capture_request WHERE library_id=?", Integer.class, library));
  }

  @Test
  void changingUrlUnderTheSameKeyIsRejected() throws Exception {
    String key = UUID.randomUUID().toString();
    capture(key);
    assertEquals(
        409, failure(() -> captures.capture("capture_editor", library, URL + "?changed=1", key)));
    assertEquals(1, documents());
    verify(client, times(1)).get(any(), any(), anyLong());
  }

  @Test
  void keysAreIsolatedByAccountAndLibraryAndNewAttemptsAllowNewSnapshots() {
    String key = UUID.randomUUID().toString();
    var first = capture(key);
    var owner = captures.capture("capture_owner", library, URL, key);
    long another = content.createLibrary("capture_editor", "另一个采集库", "");
    var other = captures.capture("capture_editor", another, URL, key);
    var fresh = capture(UUID.randomUUID().toString());
    assertEquals(
        4,
        java.util.Set.of(
                first.documentId(), owner.documentId(), other.documentId(), fresh.documentId())
            .size());
    assertEquals(3, documents());
  }

  @Test
  void aFailedAttemptCanRetryWithTheSameKey() throws Exception {
    String key = UUID.randomUUID().toString();
    doThrow(new cn.zhixu.knowledge.common.ApiException(504, "fixture timeout"))
        .when(client)
        .get(any(), any(), anyLong());
    assertEquals(504, failure(() -> capture(key)));
    assertEquals(
        "FAILED",
        jdbc.queryForObject(
            "SELECT state FROM web_capture_request WHERE library_id=? AND request_key=?",
            String.class,
            library,
            key));
    assertEquals(0, documents());
    doReturn(new WebPageClient.Response(200, null, "<title>重试</title><body>成功正文</body>"))
        .when(client)
        .get(any(), any(), anyLong());
    var result = capture(key);
    assertFalse(result.replayed());
    assertTrue(capture(key).replayed());
    assertEquals(1, documents());
    verify(client, times(2)).get(any(), any(), anyLong());
  }

  @Test
  void duplicateWhileRunningIsRefusedBeforeAnotherNetworkCall() throws Exception {
    String key = UUID.randomUUID().toString();
    when(client.get(any(), any(), anyLong()))
        .thenAnswer(
            call -> {
              assertEquals(409, failure(() -> capture(key)));
              return new WebPageClient.Response(200, null, "<title>运行中</title><body>只保存一次</body>");
            });
    capture(key);
    assertEquals(1, documents());
    verify(client, times(1)).get(any(), any(), anyLong());
  }

  @Test
  void expiredLeaseCanBeReclaimedAndTheOldWorkerCannotOverwriteTheWinner() throws Exception {
    String key = UUID.randomUUID().toString();
    var calls = new AtomicInteger();
    var winner = new AtomicReference<WebCaptureService.Result>();
    when(client.get(any(), any(), anyLong()))
        .thenAnswer(
            call -> {
              if (calls.getAndIncrement() == 0) {
                jdbc.update(
                    "UPDATE web_capture_request SET lease_until=? WHERE library_id=? AND"
                        + " request_key=?",
                    java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(5)),
                    library,
                    key);
                winner.set(capture(key));
              }
              return new WebPageClient.Response(
                  200, null, "<title>租约保护</title><body>新的执行有效</body>");
            });
    assertEquals(409, failure(() -> capture(key)));
    assertNotNull(winner.get());
    assertEquals(winner.get().documentId(), capture(key).documentId());
    assertEquals(1, documents());
    assertEquals(
        "SUCCEEDED",
        jdbc.queryForObject(
            "SELECT state FROM web_capture_request WHERE library_id=? AND request_key=?",
            String.class,
            library,
            key));
    verify(client, times(2)).get(any(), any(), anyLong());
  }

  @Test
  void replayRequiresCurrentAccessAndDoesNotRecreateDeletedContent() {
    String key = UUID.randomUUID().toString();
    var first = capture(key);
    governance.deleteDocument(
        "capture_owner",
        first.documentId(),
        content.read("capture_owner", first.documentId()).version());
    assertTrue(java.util.Set.of(404, 410).contains(failure(() -> capture(key))));
    assertEquals(1, documents());
  }

  @Test
  void aClosedDeploymentCanReplayItsCompletedResultButCannotCaptureAgain() throws Exception {
    String key = UUID.randomUUID().toString();
    var first = capture(key);
    var closed =
        new WebCaptureService(
            new WebCapturePolicy(false, "capture.example", jdbc),
            client,
            repository,
            content,
            accounts,
            jdbc,
            audit,
            clock,
            manager);
    assertEquals(
        first.documentId(), closed.capture("capture_editor", library, URL, key).documentId());
    assertEquals(
        409,
        failure(
            () -> closed.capture("capture_editor", library, URL, UUID.randomUUID().toString())));
    content.revoke("capture_owner", library, id("capture_editor"));
    assertTrue(
        java.util.Set.of(403, 404)
            .contains(failure(() -> closed.capture("capture_editor", library, URL, key))));
    verify(client, times(1)).get(any(), any(), anyLong());
  }

  @Test
  void invalidKeysAreRejectedAndHttpRetriesReturnReplayFlag() throws Exception {
    for (String key : java.util.List.of("", "bad", "1-1-1-1-1"))
      assertEquals(400, failure(() -> capture(key)));
    verifyNoInteractions(client);
    String key = UUID.randomUUID().toString();
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    for (boolean replay : java.util.List.of(false, true))
      mvc.perform(
              post("/api/libraries/" + library + "/web-captures")
                  .session(session)
                  .with(user("capture_editor"))
                  .with(csrf())
                  .contentType("application/json")
                  .content("{\"url\":\"" + URL + "\",\"requestId\":\"" + key + "\"}"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.replayed").value(replay));
    assertEquals(1, documents());
  }

  @Test
  void permanentErasureRemovesCaptureUrlsAndOldKeyCannotResurrectTheDocument() {
    String key = UUID.randomUUID().toString();
    var result = capture(key);
    governance.deleteDocument(
        "capture_owner",
        result.documentId(),
        content.read("capture_owner", result.documentId()).version());
    jdbc.update(
        "UPDATE knowledge_document SET deleted_at=? WHERE id=?",
        java.sql.Timestamp.from(
            java.time.Instant.now().minus(31, java.time.temporal.ChronoUnit.DAYS)),
        result.documentId());
    var plan = purges.preview("capture_owner", result.documentId());
    assertTrue(plan.eligible(), plan.blockers().toString());
    purges.purge(
        "capture_owner",
        result.documentId(),
        new DocumentPurgeService.Commit(
            plan.documentVersion(),
            plan.holdVersion(),
            plan.fingerprint(),
            UUID.randomUUID().toString(),
            plan.title(),
            "到期删除测试资料"));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM web_capture_result WHERE document_id=?",
            Integer.class,
            result.documentId()));
    assertEquals(404, failure(() -> capture(key)));
    assertEquals(1, documents());
  }
}
