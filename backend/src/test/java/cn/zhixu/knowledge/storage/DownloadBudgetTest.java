package cn.zhixu.knowledge.storage;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DownloadBudgetTest {
  @TempDir Path directory;

  @Test
  void deadlineIncludesExactEndpointAndRejectsBeforeOpeningResponse() throws Exception {
    var time = new AtomicLong();
    var began = new AtomicBoolean();
    try (var budget = DownloadBudget.start(Duration.ofNanos(10), time::get);
        var body = new DownloadBody(new ByteArrayInputStream(new byte[] {1}), 1)) {
      time.set(9);
      DownloadBudget.beforeResponse();
      time.set(10);
      assertEquals(
          504,
          assertThrows(
                  ApiException.class,
                  () ->
                      body.writeTo(
                          "x.txt",
                          (name, size) -> {
                            began.set(true);
                            return OutputStream.nullOutputStream();
                          }))
              .status);
      assertFalse(began.get());
    }
    DownloadBudget.beforeResponse();
  }

  @Test
  void longWriteIsDetectedAfterItReturnsAndDoesNotFlushOrReportJsonTimeout() throws Exception {
    var time = new AtomicLong();
    var flushed = new AtomicBoolean();
    var count = new AtomicLong();
    try (var budget = DownloadBudget.start(Duration.ofNanos(10), time::get);
        var body = new DownloadBody(new ByteArrayInputStream(new byte[100000]), 100000)) {
      assertThrows(
          IOException.class,
          () ->
              body.writeTo(
                  "source.bin",
                  (name, size) ->
                      new OutputStream() {
                        @Override
                        public void write(int value) {
                          fail("Use block writes");
                        }

                        @Override
                        public void write(byte[] bytes, int offset, int length) {
                          count.addAndGet(length);
                          time.set(10); // A blocking write only becomes observable when it returns.
                        }

                        @Override
                        public void flush() {
                          flushed.set(true);
                        }
                      }));
      assertEquals(65536, count.get());
      assertFalse(flushed.get());
    }
    DownloadBudget.duringTransfer();
  }

  @Test
  void originalVerificationAndTransferUseOneElapsedBudget() throws Exception {
    var time = new AtomicLong();
    var bytes = "shared budget source".getBytes(StandardCharsets.UTF_8);
    var store = new LocalObjectStore(directory.toString());
    var stored = store.put(new ByteArrayInputStream(bytes));
    try (var budget = DownloadBudget.start(Duration.ofNanos(10), time::get);
        var body = store.openVerified(stored.key(), stored.size(), stored.sha256())) {
      time.set(7); // Time already consumed after verification must not be reset for transfer.
      assertThrows(
          IOException.class,
          () ->
              body.writeTo(
                  "source.txt",
                  (name, size) ->
                      new OutputStream() {
                        @Override
                        public void write(int value) {}

                        @Override
                        public void write(byte[] data, int offset, int length) {
                          time.set(10);
                        }
                      }));
    }
  }

  @Test
  void hashLoopExpiresBeforeResponseAndCanBeRetriedWithoutLeakingSource() throws Exception {
    var ticks = new AtomicLong();
    var store = new LocalObjectStore(directory.toString());
    var stored = store.put(new ByteArrayInputStream(new byte[500000]));
    try (var budget = DownloadBudget.start(Duration.ofNanos(4), ticks::getAndIncrement)) {
      assertEquals(
          504,
          assertThrows(
                  ApiException.class,
                  () -> store.openVerified(stored.key(), stored.size(), stored.sha256()))
              .status);
    }
    try (var source = store.openVerified(stored.key(), stored.size(), stored.sha256())) {
      assertEquals(stored.size(), source.length());
    }
    store.remove(stored.key());
    assertFalse(Files.exists(store.path(stored.key())));
  }

  @Test
  void eofAndFlushStillEnforceBudgetAndScopeDoesNotLeakIntoNextRequest() throws Exception {
    var time = new AtomicLong();
    var began = new AtomicBoolean();
    var flushed = new AtomicBoolean();
    try (var budget = DownloadBudget.start(Duration.ofNanos(10), time::get);
        var body =
            new DownloadBody(
                new ByteArrayInputStream(new byte[0]) {
                  @Override
                  public synchronized int read(byte[] data, int offset, int length) {
                    time.set(10);
                    return -1;
                  }
                },
                0)) {
      assertThrows(
          IOException.class,
          () ->
              body.writeTo(
                  "empty",
                  (name, size) -> {
                    began.set(true);
                    return new OutputStream() {
                      @Override
                      public void write(int value) {}

                      @Override
                      public void flush() {
                        flushed.set(true);
                      }
                    };
                  }));
      assertTrue(began.get());
      assertFalse(flushed.get());
    }
    var output = new ByteArrayOutputStream();
    try (var body = new DownloadBody(new ByteArrayInputStream(new byte[] {1}), 1)) {
      body.writeTo("next", (name, size) -> output);
    }
    assertArrayEquals(new byte[] {1}, output.toByteArray());
  }

  @Test
  void inlineIntegrityChecksRespectExistingBudgetAndScopeCloseIsIdempotent() throws Exception {
    var ticks = new AtomicLong();
    var bytes = new byte[] {1};
    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    var scope = DownloadBudget.start(Duration.ofNanos(1), ticks::getAndIncrement);
    try {
      assertEquals(
          504,
          assertThrows(ApiException.class, () -> DownloadBody.inline(bytes, bytes.length, hash))
              .status);
    } finally {
      scope.close();
      scope.close();
    }
    try (var body = DownloadBody.inline(bytes, bytes.length, hash)) {
      assertEquals(1, body.length());
    }
  }

  @Test
  void budgetUsesMonotonicElapsedTimeAcrossNanoTimeWrapAndRejectsInvalidDurations() {
    var time = new AtomicLong(Long.MAX_VALUE - 4);
    try (var budget = DownloadBudget.start(Duration.ofNanos(10), time::get)) {
      time.set(Long.MIN_VALUE + 4);
      DownloadBudget.beforeResponse();
      time.set(Long.MIN_VALUE + 5);
      assertEquals(504, assertThrows(ApiException.class, DownloadBudget::beforeResponse).status);
    }
    assertThrows(IllegalArgumentException.class, () -> DownloadBudget.start(Duration.ZERO));
    assertThrows(IllegalArgumentException.class, () -> DownloadBudget.start(Duration.ofNanos(-1)));
  }
}
