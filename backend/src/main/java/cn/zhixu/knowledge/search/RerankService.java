package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.common.ApiException;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/** Bounded protocol execution, strict all-candidate validation, never stores request text. */
@Service
public class RerankService {
  public record Info(
      boolean requested,
      boolean attempted,
      boolean applied,
      String reason,
      String model,
      String strategy,
      String candidateFingerprint) {}

  public record Plan(
      boolean requested,
      RerankProvider provider,
      String identity,
      Set<Long> approval,
      RerankProvider.Request request,
      String reason,
      String fingerprint) {}

  public record Decision(List<Integer> order, List<Double> scores, Info info) {}

  private final ObjectProvider<RerankProvider> providers;
  private final ThreadPoolExecutor executor =
      new ThreadPoolExecutor(
          2,
          2,
          30,
          TimeUnit.SECONDS,
          new SynchronousQueue<>(),
          r -> {
            var t = new Thread(r, "knowledge-rerank");
            t.setDaemon(true);
            return t;
          },
          new ThreadPoolExecutor.AbortPolicy());

  public RerankService(ObjectProvider<RerankProvider> providers) {
    this.providers = providers;
  }

  @PreDestroy
  void close() {
    executor.shutdownNow();
  }

  public static String fingerprint(List<FulltextSearchService.Item> items) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var i : items) {
        digest.update(
            (i.id() + ":" + i.version() + ":" + i.libraryId() + "\n")
                .getBytes(StandardCharsets.UTF_8));
        digest.update(i.snippet().getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  public Plan prepare(
      boolean requested,
      String question,
      List<Long> scope,
      List<FulltextSearchService.Item> items,
      long total,
      String effectiveMode,
      String sort) {
    var fingerprint = items.size() == total && total <= 50 ? fingerprint(items) : null;
    String reason =
        !requested
            ? "DISABLED"
            : effectiveMode.equals("fulltext")
                ? "BASELINE_FALLBACK"
                : !sort.equals("relevance")
                    ? "SORT_OVERRIDE"
                    : total == 0
                        ? "EMPTY"
                        : total > 50 || items.size() != total ? "CANDIDATE_LIMIT" : null;
    if (reason != null) return new Plan(requested, null, null, Set.of(), null, reason, fingerprint);
    var provider = providers.getIfAvailable();
    if (provider == null)
      return new Plan(true, null, null, Set.of(), null, "NOT_CONFIGURED", fingerprint);
    var identity = provider.identity();
    var approval = Set.copyOf(provider.approvedLibraries());
    if (identity == null || identity.isBlank() || identity.length() > 200)
      throw ApiException.conflict();
    if (!approval.containsAll(scope))
      return new Plan(true, null, identity, approval, null, "SCOPE_NOT_APPROVED", fingerprint);
    var texts = new ArrayList<String>();
    int budget = 0;
    for (var item : items) {
      String s = item.snippet();
      int n = s.codePointCount(0, s.length());
      if (n > 320) s = s.substring(0, s.offsetByCodePoints(0, 319)) + "…";
      budget += s.codePointCount(0, s.length());
      texts.add(s);
    }
    if (budget > 16000)
      return new Plan(true, null, identity, approval, null, "TEXT_BUDGET", fingerprint);
    return new Plan(
        true,
        provider,
        identity,
        approval,
        new RerankProvider.Request(identity, fingerprint, question, List.copyOf(texts)),
        null,
        fingerprint);
  }

  public void verify(Plan p) {
    if (p.provider() == null) return;
    if (providers.getIfAvailable() != p.provider()
        || !p.identity().equals(p.provider().identity())
        || !p.approval().equals(p.provider().approvedLibraries())) throw ApiException.conflict();
  }

  public Decision execute(Plan p) {
    if (p.reason() != null) return failed(p, false, p.reason());
    verify(p);
    Future<RerankProvider.Response> f;
    try {
      f = executor.submit(() -> p.provider().score(p.request()));
    } catch (RejectedExecutionException busy) {
      return failed(p, false, "BUSY");
    }
    try {
      var response = f.get(8, TimeUnit.SECONDS);
      return validate(p, response);
    } catch (TimeoutException timeout) {
      f.cancel(true);
      return failed(p, true, "TIMEOUT");
    } catch (InterruptedException interrupted) {
      f.cancel(true);
      Thread.currentThread().interrupt();
      return failed(p, true, "INTERRUPTED");
    } catch (ExecutionException unavailable) {
      return failed(p, true, "MODEL_UNAVAILABLE");
    }
  }

  public static Decision validate(Plan p, RerankProvider.Response response) {
    int size = p.request().documents().size();
    if (response == null
        || !p.identity().equals(response.identity())
        || !p.fingerprint().equals(response.candidateFingerprint())
        || response.ranks() == null
        || response.ranks().size() != size) return failed(p, true, "MALFORMED_RESPONSE");
    var seen = new HashSet<Integer>();
    for (var r : response.ranks())
      if (r == null
          || r.index() == null
          || r.index() < 0
          || r.index() >= size
          || !seen.add(r.index())
          || r.score() == null
          || !Double.isFinite(r.score())) return failed(p, true, "MALFORMED_RESPONSE");
    var rows =
        response.ranks().stream()
            .sorted(
                Comparator.comparingDouble((RerankProvider.Rank r) -> r.score())
                    .reversed()
                    .thenComparingInt(RerankProvider.Rank::index))
            .toList();
    return new Decision(
        rows.stream().map(RerankProvider.Rank::index).toList(),
        rows.stream().map(RerankProvider.Rank::score).toList(),
        new Info(true, true, true, null, p.identity(), "authorized-rerank-v1", p.fingerprint()));
  }

  private static Decision failed(Plan p, boolean attempted, String reason) {
    return new Decision(
        List.of(),
        List.of(),
        new Info(
            p.requested(),
            attempted,
            false,
            reason,
            p.identity(),
            "authorized-original-ranking-v1",
            p.fingerprint()));
  }
}
