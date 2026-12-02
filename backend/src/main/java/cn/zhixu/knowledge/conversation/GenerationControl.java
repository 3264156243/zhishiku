package cn.zhixu.knowledge.conversation;

import cn.zhixu.knowledge.common.ApiException;
import java.util.concurrent.*;

/** Scoped checkpoints used by cooperating model adapters; never retained after the request. */
public final class GenerationControl {
  private static final ThreadLocal<Runnable> CURRENT = new ThreadLocal<>();

  private GenerationControl() {}

  public static class Stopped extends ApiException {
    public Stopped(int status, String message) {
      super(status, message);
    }
  }

  public static final class Disconnected extends Stopped {
    public Disconnected() {
      super(409, "生成连接已断开");
    }
  }

  public static final class Scope implements AutoCloseable {
    private final Runnable previous;

    private Scope(Runnable previous) {
      this.previous = previous;
    }

    @Override
    public void close() {
      if (previous == null) CURRENT.remove();
      else CURRENT.set(previous);
    }
  }

  public static Scope bind(Runnable check) {
    var previous = CURRENT.get();
    CURRENT.set(check);
    return new Scope(previous);
  }

  public static void check() {
    var action = CURRENT.get();
    if (action == null) return;
    try {
      action.run();
      GenerationDelivery.pulse();
    } catch (Stopped failure) {
      throw failure;
    } catch (ApiException failure) {
      throw new Stopped(failure.status, failure.getMessage());
    }
  }

  public static <T> T await(CompletableFuture<T> future, int seconds)
      throws InterruptedException, ExecutionException, TimeoutException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    try {
      while (true) {
        if (future.isDone()) return future.get();
        check();
        long left = deadline - System.nanoTime();
        if (left <= 0) throw new TimeoutException();
        try {
          return future.get(
              Math.min(left, TimeUnit.MILLISECONDS.toNanos(250)), TimeUnit.NANOSECONDS);
        } catch (TimeoutException polling) {
          if (System.nanoTime() >= deadline) throw polling;
        }
      }
    } catch (RuntimeException | InterruptedException | TimeoutException failure) {
      future.cancel(true);
      throw failure;
    }
  }
}
