package cn.zhixu.knowledge.web;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.common.ErrorHandler;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.content.RevisionService;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class DownloadAdmissionTest {
  DownloadAdmission admission() {
    return new DownloadAdmission(2, 1, 2, 120);
  }

  @Test
  void simultaneousRequestsHaveGlobalAndIndependentPerAccountLimits() throws Exception {
    var gate = admission();
    var entered = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var alice = executor.submit(() -> hold(gate, "alice", entered, release));
      var bob = executor.submit(() -> hold(gate, "bob", entered, release));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      var response = new MockHttpServletResponse();
      var began = new AtomicBoolean();
      assertEquals(
          429,
          assertThrows(
                  ApiException.class,
                  () -> gate.download("charlie", response, () -> began.set(true)))
              .status);
      assertEquals("2", response.getHeader("Retry-After"));
      assertEquals("no-store", response.getHeader("Cache-Control"));
      assertFalse(began.get());
      release.countDown();
      assertTrue(alice.get(5, TimeUnit.SECONDS));
      assertTrue(bob.get(5, TimeUnit.SECONDS));
      gate.download("charlie", new MockHttpServletResponse(), () -> began.set(true));
      assertTrue(began.get());
    } finally {
      release.countDown();
    }
  }

  static boolean hold(
      DownloadAdmission gate, String actor, CountDownLatch entered, CountDownLatch release)
      throws IOException {
    gate.download(
        actor,
        new MockHttpServletResponse(),
        () -> {
          entered.countDown();
          try {
            if (!release.await(5, TimeUnit.SECONDS))
              throw new IOException("Test coordination timed out");
          } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException(failure);
          }
        });
    return true;
  }

  @Test
  void sameAccountCannotUseBothSlotsButAnotherAccountCan() throws Exception {
    var gate = admission();
    gate.download(
        "alice",
        new MockHttpServletResponse(),
        () -> {
          assertEquals(
              429,
              assertThrows(
                      ApiException.class,
                      () ->
                          gate.download(
                              "alice", new MockHttpServletResponse(), () -> fail("Must not run")))
                  .status);
          var ran = new AtomicBoolean();
          gate.download("bob", new MockHttpServletResponse(), () -> ran.set(true));
          assertTrue(ran.get());
        });
    gate.download("alice", new MockHttpServletResponse(), () -> {});
  }

  @Test
  void businessFailureDisconnectAndUnexpectedFailureReleaseBothCounters() throws Exception {
    var gate = admission();
    for (var failure :
        List.<Exception>of(
            new ApiException(403, "无权执行此操作"),
            new ApiException(503, "原文件完整性校验失败"),
            new IOException("Disconnected"),
            new IllegalStateException("Unexpected failure"))) {
      assertThrows(
          failure.getClass(),
          () ->
              gate.download(
                  "alice",
                  new MockHttpServletResponse(),
                  () -> {
                    if (failure instanceof IOException io) throw io;
                    throw (RuntimeException) failure;
                  }));
      gate.download("alice", new MockHttpServletResponse(), () -> {});
    }
  }

  @Test
  void configurationMustBeBoundedAndAnonymousInputNeverEntersService() {
    assertThrows(IllegalArgumentException.class, () -> new DownloadAdmission(0, 1, 2, 120));
    assertThrows(IllegalArgumentException.class, () -> new DownloadAdmission(2, 3, 2, 120));
    assertThrows(IllegalArgumentException.class, () -> new DownloadAdmission(2, 1, 0, 120));
    assertThrows(IllegalArgumentException.class, () -> new DownloadAdmission(2, 1, 2, 0));
    assertThrows(IllegalArgumentException.class, () -> new DownloadAdmission(65, 1, 2, 120));
    assertThrows(IllegalArgumentException.class, () -> new DownloadAdmission(2, 1, 61, 120));
    assertThrows(IllegalArgumentException.class, () -> new DownloadAdmission(2, 1, 2, 3601));
    assertEquals(
        401,
        assertThrows(
                ApiException.class,
                () ->
                    admission()
                        .download(null, new MockHttpServletResponse(), () -> fail("No actor")))
            .status);
  }

  @Test
  void currentAndHistoryEndpointsShareAdmissionAndReturnRetryAfterWithoutCallingServices()
      throws Exception {
    var gate = admission();
    var current = mock(GovernanceService.class);
    var history = mock(RevisionService.class);
    var mvc =
        MockMvcBuilders.standaloneSetup(
                new GovernanceController(
                    current, gate, new com.fasterxml.jackson.databind.ObjectMapper()),
                new RevisionController(
                    history, gate, new com.fasterxml.jackson.databind.ObjectMapper()))
            .setControllerAdvice(new ErrorHandler())
            .build();
    gate.download(
        "alice",
        new MockHttpServletResponse(),
        () -> {
          try {
            for (var url :
                List.of(
                    "/api/documents/9999/download",
                    "/api/documents/9999/versions/1/download",
                    "/api/documents/9999/versions/1/preview"))
              mvc.perform(post(url).principal(() -> "alice"))
                  .andExpect(status().isTooManyRequests())
                  .andExpect(header().string("Retry-After", "2"))
                  .andExpect(header().string("Cache-Control", "no-store"))
                  .andExpect(jsonPath("$.message").value("下载任务较多，请稍后重试"));
          } catch (Exception failure) {
            throw new IOException(failure);
          }
        });
    verifyNoInteractions(current, history);
  }

  @Test
  void permissionFailureStillComesFromServiceAndDoesNotPoisonNextEndpointRequest()
      throws Exception {
    var gate = admission();
    var current = mock(GovernanceService.class);
    var history = mock(RevisionService.class);
    doThrow(ApiException.hidden()).when(current).download(eq("alice"), eq(7L), any());
    var mvc =
        MockMvcBuilders.standaloneSetup(
                new GovernanceController(
                    current, gate, new com.fasterxml.jackson.databind.ObjectMapper()),
                new RevisionController(
                    history, gate, new com.fasterxml.jackson.databind.ObjectMapper()))
            .setControllerAdvice(new ErrorHandler())
            .build();
    mvc.perform(post("/api/documents/7/download").principal(() -> "alice"))
        .andExpect(status().isNotFound());
    mvc.perform(post("/api/documents/7/versions/1/download").principal(() -> "alice"))
        .andExpect(status().isOk());
    verify(current).download(eq("alice"), eq(7L), any());
    verify(history).download(eq("alice"), eq(7L), eq(1L), any());
  }
}
