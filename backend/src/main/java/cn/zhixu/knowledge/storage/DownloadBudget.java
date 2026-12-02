package cn.zhixu.knowledge.storage;

import cn.zhixu.knowledge.common.ApiException;
import java.io.IOException;
import java.time.Duration;
import java.util.function.LongSupplier;

/** Cooperative request budget; a blocking I/O call cannot be interrupted by this budget. */
public final class DownloadBudget implements AutoCloseable {
  private static final ThreadLocal<DownloadBudget> CURRENT = new ThreadLocal<>();
  private final DownloadBudget previous;
  private final LongSupplier ticker;
  private final long started;
  private final long maximumNanos;
  private boolean closed;

  private DownloadBudget(Duration maximum, LongSupplier ticker) {
    if (maximum.isNegative() || maximum.isZero())
      throw new IllegalArgumentException("Download budget must be positive");
    this.maximumNanos = maximum.toNanos();
    this.ticker = ticker;
    this.started = ticker.getAsLong();
    this.previous = CURRENT.get();
    CURRENT.set(this);
  }

  public static DownloadBudget start(Duration maximum) {
    return start(maximum, System::nanoTime);
  }

  static DownloadBudget start(Duration maximum, LongSupplier ticker) {
    return new DownloadBudget(maximum, ticker);
  }

  private static boolean expired() {
    var budget = CURRENT.get();
    return budget != null && budget.ticker.getAsLong() - budget.started >= budget.maximumNanos;
  }

  public static void beforeResponse() {
    if (expired()) throw new ApiException(504, "下载处理超时，请稍后重试");
  }

  public static void duringTransfer() throws IOException {
    if (expired()) throw new IOException("Download processing budget exceeded");
  }

  @Override
  public void close() {
    if (closed) return;
    closed = true;
    if (previous == null) CURRENT.remove();
    else CURRENT.set(previous);
  }
}
