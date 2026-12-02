package cn.zhixu.knowledge.conversation;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GenerationControlTest {
  @Test
  void stoppedWaitCancelsPendingFutureAndDoesNotLeakItsCheckpoint() throws Exception {
    var pending = new CompletableFuture<String>();
    try (var scope =
        GenerationControl.bind(
            () -> {
              throw new ApiException(409, "生成已停止");
            })) {
      assertEquals(
          409,
          assertThrows(GenerationControl.Stopped.class, () -> GenerationControl.await(pending, 5))
              .status);
      assertTrue(pending.isCancelled());
    }
    assertEquals("ok", GenerationControl.await(CompletableFuture.completedFuture("ok"), 1));
  }

  @Test
  void timeoutCancelsTheFuture() {
    var pending = new CompletableFuture<String>();
    assertThrows(TimeoutException.class, () -> GenerationControl.await(pending, 1));
    assertTrue(pending.isCancelled());
  }

  @Test
  void nestedScopesRestoreThePreviousCheckpoint() {
    var count = new AtomicInteger();
    try (var outer = GenerationControl.bind(() -> count.addAndGet(1))) {
      GenerationControl.check();
      try (var inner = GenerationControl.bind(() -> count.addAndGet(10))) {
        GenerationControl.check();
      }
      GenerationControl.check();
    }
    GenerationControl.check();
    assertEquals(12, count.get());
  }
}
