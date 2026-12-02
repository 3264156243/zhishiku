package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.storage.DownloadBudget;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Single-process, non-queuing admission before download transaction and long-lived locks. */
@Component
public class DownloadAdmission {
  @FunctionalInterface
  public interface Action {
    void run() throws IOException;
  }

  private final int globalLimit;
  private final int perAccountLimit;
  private final int retryAfterSeconds;
  private final Duration maximumDuration;
  private final Map<String, Integer> activeAccounts = new HashMap<>();
  private int active;

  public DownloadAdmission(
      @Value("${knowledge.download.max-concurrent:2}") int globalLimit,
      @Value("${knowledge.download.max-per-account:1}") int perAccountLimit,
      @Value("${knowledge.download.retry-after-seconds:2}") int retryAfterSeconds,
      @Value("${knowledge.download.max-duration-seconds:120}") int maximumSeconds) {
    if (globalLimit < 1
        || globalLimit > 64
        || perAccountLimit < 1
        || perAccountLimit > globalLimit
        || retryAfterSeconds < 1
        || retryAfterSeconds > 60
        || maximumSeconds < 1
        || maximumSeconds > 3600)
      throw new IllegalArgumentException("Invalid download admission configuration");
    this.globalLimit = globalLimit;
    this.perAccountLimit = perAccountLimit;
    this.retryAfterSeconds = retryAfterSeconds;
    this.maximumDuration = Duration.ofSeconds(maximumSeconds);
  }

  public void download(String actor, HttpServletResponse response, Action action)
      throws IOException {
    if (actor == null || actor.isBlank()) throw new ApiException(401, "请先登录");
    if (!acquire(actor)) {
      response.setHeader("Retry-After", Integer.toString(retryAfterSeconds));
      response.setHeader("Cache-Control", "no-store");
      throw new ApiException(429, "下载任务较多，请稍后重试");
    }
    try (var budget = DownloadBudget.start(maximumDuration)) {
      action.run();
    } finally {
      release(actor);
    }
  }

  private synchronized boolean acquire(String actor) {
    int accountActive = activeAccounts.getOrDefault(actor, 0);
    if (active >= globalLimit || accountActive >= perAccountLimit) return false;
    active++;
    activeAccounts.put(actor, accountActive + 1);
    return true;
  }

  private synchronized void release(String actor) {
    active--;
    int remaining = activeAccounts.get(actor) - 1;
    if (remaining == 0) activeAccounts.remove(actor);
    else activeAccounts.put(actor, remaining);
  }
}
