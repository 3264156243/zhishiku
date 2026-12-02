package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.analytics.UsageMetricRecorder;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.conversation.CitationLocator;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Explicit search orchestration. Model requests never run while holding library/database locks. */
@Service
public class HybridSearchService {
  public record Input(
      String q,
      List<Long> libraryIds,
      Long folderId,
      Long tagId,
      int page,
      int pageSize,
      String method,
      FulltextSearchService.Filters filters,
      boolean rerank) {
    public Input(
        String q,
        List<Long> libraryIds,
        Long folderId,
        Long tagId,
        int page,
        int pageSize,
        String method,
        FulltextSearchService.Filters filters) {
      this(q, libraryIds, folderId, tagId, page, pageSize, method, filters, false);
    }
  }

  public record Result(
      List<FulltextSearchService.Item> items,
      long total,
      int page,
      int pageSize,
      String engine,
      String requestedMode,
      String effectiveMode,
      String fallbackReason,
      String strategy,
      String model,
      boolean vectorAttempted,
      Instant asOf,
      List<Long> resolvedLibraries,
      Map<Long, String> matches,
      RerankService.Info rerank) {
    public Result(
        List<FulltextSearchService.Item> items,
        long total,
        int page,
        int pageSize,
        String engine,
        String requestedMode,
        String effectiveMode,
        String fallbackReason,
        String strategy,
        String model,
        boolean vectorAttempted,
        Instant asOf,
        List<Long> resolvedLibraries,
        Map<Long, String> matches) {
      this(
          items,
          total,
          page,
          pageSize,
          engine,
          requestedMode,
          effectiveMode,
          fallbackReason,
          strategy,
          model,
          vectorAttempted,
          asOf,
          resolvedLibraries,
          matches,
          null);
    }
  }

  private record Ranking(Result result, RerankService.Plan plan, Map<Long, String> indexIdentity) {}

  private record Prepared(
      Input input,
      List<Long> scope,
      long authVersion,
      HybridAnswerRetrieval.QueryPlan plan,
      String reason) {}

  private final FulltextSearchService search;
  private final HybridAnswerRetrieval hybrid;
  private final SiliconFlowEmbedding embedding;
  private final ContentRepository content;
  private final AccountService accounts;
  private final CitationLocator citations;
  private final Clock clock;
  private final UsageMetricRecorder metrics;
  private final RerankService reranks;
  private final TransactionTemplate tx;

  public HybridSearchService(
      FulltextSearchService search,
      HybridAnswerRetrieval hybrid,
      SiliconFlowEmbedding embedding,
      ContentRepository content,
      AccountService accounts,
      CitationLocator citations,
      Clock clock,
      UsageMetricRecorder metrics,
      RerankService reranks,
      PlatformTransactionManager manager) {
    this.search = search;
    this.hybrid = hybrid;
    this.embedding = embedding;
    this.content = content;
    this.accounts = accounts;
    this.citations = citations;
    this.clock = clock;
    this.metrics = metrics;
    this.reranks = reranks;
    tx = new TransactionTemplate(manager);
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  private long user(String actor) {
    var a = accounts.require(actor);
    if (a.mustChangePassword()) throw ApiException.forbidden();
    return a.id();
  }

  private void validate(Input i) {
    if (i == null
        || i.q() == null
        || i.q().isBlank()
        || i.q().strip().codePointCount(0, i.q().strip().length()) > 256
        || i.libraryIds() == null
        || i.libraryIds().size() > 100
        || i.libraryIds().stream().anyMatch(x -> x == null || x <= 0)
        || i.libraryIds().stream().distinct().count() != i.libraryIds().size()
        || i.page() < 1
        || i.pageSize() < 1
        || i.pageSize() > 50
        || i.method() == null
        || !List.of("semantic", "hybrid").contains(i.method()))
      throw new ApiException(400, "请提供有效搜索词、范围、模式及分页参数");
  }

  private List<Long> scope(String actor, Input input) {
    var readable = content.accessibleLibraryIds(user(actor), null);
    if (!readable.containsAll(input.libraryIds())) throw ApiException.hidden();
    var selected =
        (input.libraryIds().isEmpty() ? readable : input.libraryIds()).stream().sorted().toList();
    if (selected.size() > 100) throw new ApiException(400, "请选择最多100个知识库");
    lock(actor, selected);
    return selected;
  }

  private void lock(String actor, List<Long> scope) {
    long u = user(actor);
    for (long l : scope) {
      content.lock(l);
      content.role(l, u);
    }
    user(actor);
  }

  private Prepared prepare(String actor, Input input) {
    validate(input);
    var scope = scope(actor, input);
    long version = accounts.require(actor).authVersion();
    var candidates =
        search.retrievalCandidates(actor, scope, input.folderId(), input.tagId(), input.filters());
    String reason =
        scope.isEmpty()
            ? "EMPTY_SCOPE"
            : input.filters().includeInactive()
                ? "HISTORY_MODE"
                : !embedding.libraries().containsAll(scope)
                    ? "SCOPE_NOT_APPROVED"
                    : candidates.total() > 200 ? "CANDIDATE_LIMIT" : null;
    HybridAnswerRetrieval.QueryPlan plan = null;
    if (reason == null) {
      plan = hybrid.prepareQuery(actor, input.q().strip(), scope, scope, "fulltext", true);
      if (!plan.enabled()) reason = "NO_CURRENT_INDEX";
      else {
        var eligible =
            candidates.items().stream()
                .map(FulltextSearchService.Item::id)
                .collect(java.util.stream.Collectors.toSet());
        reason = coverage(actor, scope, eligible);
      }
    }
    return new Prepared(input, scope, version, plan, reason);
  }

  private void verify(String actor, Prepared p) {
    lock(actor, p.scope());
    if (accounts.require(actor).authVersion() != p.authVersion())
      throw new ApiException(401, "账号状态已变化，请重新登录");
    if (p.plan() != null && !hybrid.currentApproval(p.plan())) throw ApiException.conflict();
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public Result query(String actor, Input input, Runnable identity) {
    return query(actor, input, identity, null);
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public Result query(String actor, Input input, Runnable identity, String telemetryKey) {
    if (telemetryKey != null
        && !telemetryKey.matches(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
      throw new ApiException(400, "检索统计标识无效");
    identity.run();
    var p = tx.execute(s -> prepare(actor, input));
    identity.run();
    if (p.reason() != null)
      return tx.execute(
          s -> {
            verify(actor, p);
            identity.run();
            var result = fallback(actor, p, p.reason(), false);
            var ranking = ranking(actor, p, result);
            return complete(
                actor,
                p,
                ranked(p, ranking, reranks.execute(ranking.plan())),
                telemetryKey,
                identity);
          });
    tx.executeWithoutResult(
        s -> {
          verify(actor, p);
          identity.run();
        });
    var vector = hybrid.executeQuery(p.plan());
    identity.run();
    var ranking =
        tx.execute(
            s -> {
              verify(actor, p);
              identity.run();
              var result = finish(actor, p, vector);
              return ranking(actor, p, result);
            });
    identity.run();
    // No provider may observe a stale candidate set or changed approval while waiting for locks.
    tx.executeWithoutResult(
        s -> {
          verifyRanking(actor, p, ranking);
          identity.run();
        });
    var decision = reranks.execute(ranking.plan());
    identity.run();
    return tx.execute(
        s -> {
          verifyRanking(actor, p, ranking);
          identity.run();
          return complete(actor, p, ranked(p, ranking, decision), telemetryKey, identity);
        });
  }

  private Ranking ranking(String actor, Prepared p, Result result) {
    var plan =
        reranks.prepare(
            p.input().rerank(),
            p.input().q(),
            p.scope(),
            result.items(),
            result.total(),
            result.effectiveMode(),
            p.input().filters().sort());
    var identity =
        plan.provider() == null
            ? Map.<Long, String>of()
            : search.retrievalIndexIdentity(actor, p.scope(), versions(result));
    return new Ranking(result, plan, identity);
  }

  private Map<Long, Long> versions(Result r) {
    var values = new LinkedHashMap<Long, Long>();
    for (var i : r.items()) values.put(i.id(), i.version());
    return values;
  }

  private void verifyRanking(String actor, Prepared p, Ranking ranking) {
    verify(actor, p);
    reranks.verify(ranking.plan());
    search.verifyRetrievalPage(actor, p.scope(), versions(ranking.result()));
    if (ranking.plan().provider() != null
        && !ranking
            .indexIdentity()
            .equals(search.retrievalIndexIdentity(actor, p.scope(), versions(ranking.result()))))
      throw ApiException.conflict();
  }

  private Result ranked(Prepared p, Ranking ranking, RerankService.Decision decision) {
    var r = ranking.result();
    var all = r.items();
    if (decision.info().applied()) {
      var reordered = new ArrayList<FulltextSearchService.Item>();
      for (int n = 0; n < decision.order().size(); n++) {
        var item = all.get(decision.order().get(n));
        reordered.add(copy(item, item.snippet(), item.bodyMatch(), decision.scores().get(n)));
      }
      all = List.copyOf(reordered);
    }
    // Full small candidate sets are held internally until ranking/verification finishes.
    var selected = all;
    if (!r.effectiveMode().equals("fulltext") && r.total() <= 50)
      selected =
          all.stream()
              .skip((long) (p.input().page() - 1) * p.input().pageSize())
              .limit(p.input().pageSize())
              .toList();
    var matches = new LinkedHashMap<Long, String>();
    for (var i : selected)
      if (r.matches().containsKey(i.id())) matches.put(i.id(), r.matches().get(i.id()));
    return new Result(
        selected,
        r.total(),
        p.input().page(),
        p.input().pageSize(),
        r.engine(),
        r.requestedMode(),
        r.effectiveMode(),
        r.fallbackReason(),
        r.strategy(),
        r.model(),
        r.vectorAttempted(),
        r.asOf(),
        r.resolvedLibraries(),
        matches,
        decision.info());
  }

  private Result complete(
      String actor, Prepared p, Result result, String telemetryKey, Runnable identity) {
    verify(actor, p);
    identity.run();
    // Same scope as existing keyword statistics: an explicit single library, first page only.
    if (p.input().libraryIds().size() == 1 && p.input().page() == 1)
      metrics.search(
          user(actor),
          p.scope().getFirst(),
          result.total() == 0,
          telemetryKey == null ? null : telemetryKey.toLowerCase(Locale.ROOT));
    verify(actor, p);
    identity.run();
    return result;
  }

  private FulltextSearchService.Result keywords(String actor, Prepared p, int page, int size) {
    return search.retrievalKeyword(
        actor,
        p.input().q(),
        p.scope(),
        p.input().folderId(),
        p.input().tagId(),
        page,
        size,
        p.input().filters());
  }

  private Result fallback(String actor, Prepared p, String reason, boolean attempted) {
    var r = keywords(actor, p, p.input().page(), p.input().pageSize());
    return new Result(
        r.items(),
        r.total(),
        r.page(),
        r.pageSize(),
        r.engine(),
        p.input().method(),
        "fulltext",
        reason,
        "authorized-search-keyword-v1",
        attempted ? SiliconFlowEmbedding.MODEL : null,
        attempted,
        clock.instant(),
        p.scope(),
        Map.of());
  }

  private Result finish(String actor, Prepared p, HybridAnswerRetrieval.QueryVector vector) {
    if (vector.vector() == null) return fallback(actor, p, "VECTOR_UNAVAILABLE", true);
    if (search.embeddingChunks(actor, p.scope(), 4097).size() > 4096)
      return fallback(actor, p, "INDEX_CAPACITY", true);
    var candidates =
        search.retrievalCandidates(
            actor, p.scope(), p.input().folderId(), p.input().tagId(), p.input().filters());
    if (candidates.total() > 200) return fallback(actor, p, "CANDIDATE_LIMIT", true);
    var metadata = new HashMap<Long, FulltextSearchService.Item>();
    for (var item : candidates.items()) metadata.put(item.id(), item);
    var coverage = coverage(actor, p.scope(), metadata.keySet());
    if (coverage != null) return fallback(actor, p, coverage, true);
    var semantic = new LinkedHashMap<Long, FulltextSearchService.Item>();
    for (var m : hybrid.matchesForQuery(actor, p.plan(), vector)) {
      var item = metadata.get(m.id());
      if (item == null || item.version() != m.version()) continue;
      content.requireReadable(m.id(), user(actor));
      var doc = content.document(m.id());
      var capture = citations.indexedCapture(doc, m.segment(), m.start(), m.end());
      if (capture != null) semantic.put(m.id(), copy(item, capture.quote(), true, 0));
    }
    var lexical = new LinkedHashMap<Long, FulltextSearchService.Item>();
    if (p.input().method().equals("hybrid"))
      for (int page = 1; page <= 4; page++) {
        var r = keywords(actor, p, page, 50);
        for (var item : r.items()) lexical.put(item.id(), item);
        if (page * 50 >= r.total()) break;
      }
    var scores = new HashMap<Long, Double>();
    var items = new LinkedHashMap<Long, FulltextSearchService.Item>();
    var kinds = new HashMap<Long, String>();
    int rank = 0;
    for (var item : lexical.values()) {
      items.put(item.id(), item);
      scores.put(item.id(), 1.0 / (60 + (++rank)));
      kinds.put(item.id(), "KEYWORD");
    }
    rank = 0;
    for (var item : semantic.values()) {
      items.put(item.id(), item);
      scores.merge(item.id(), 1.0 / (60 + (++rank)), Double::sum);
      kinds.put(item.id(), lexical.containsKey(item.id()) ? "BOTH" : "SEMANTIC");
    }
    Comparator<FulltextSearchService.Item> order =
        Comparator.comparingDouble((FulltextSearchService.Item i) -> scores.get(i.id()))
            .reversed()
            .thenComparing(Comparator.comparingLong(FulltextSearchService.Item::id).reversed());
    if (p.input().filters().sort().equals("updated-desc"))
      order =
          Comparator.comparing(FulltextSearchService.Item::updatedAt)
              .reversed()
              .thenComparing(Comparator.comparingLong(FulltextSearchService.Item::id).reversed());
    if (p.input().filters().sort().equals("updated-asc"))
      order =
          Comparator.comparing(FulltextSearchService.Item::updatedAt)
              .thenComparingLong(FulltextSearchService.Item::id);
    var sorted = items.values().stream().sorted(order).toList();
    long offset = sorted.size() <= 50 ? 0 : (long) (p.input().page() - 1) * p.input().pageSize();
    var selected =
        sorted.stream()
            .skip(offset)
            .limit(sorted.size() <= 50 ? 50 : p.input().pageSize())
            .map(i -> copy(i, i.snippet(), i.bodyMatch(), scores.get(i.id())))
            .toList();
    var visible = new LinkedHashMap<Long, String>();
    for (var i : selected) visible.put(i.id(), kinds.get(i.id()));
    var versions = new LinkedHashMap<Long, Long>();
    for (var i : selected) versions.put(i.id(), i.version());
    search.verifyRetrievalPage(actor, p.scope(), versions);
    user(actor);
    return new Result(
        selected,
        sorted.size(),
        p.input().page(),
        p.input().pageSize(),
        "authorized-semantic-search-v1",
        p.input().method(),
        p.input().method(),
        null,
        p.input().method().equals("hybrid")
            ? "authorized-search-hybrid-rrf-v1"
            : "authorized-search-semantic-rank-v1",
        SiliconFlowEmbedding.MODEL,
        true,
        clock.instant(),
        p.scope(),
        visible);
  }

  private static FulltextSearchService.Item copy(
      FulltextSearchService.Item i, String quote, boolean body, double score) {
    return new FulltextSearchService.Item(
        i.id(),
        i.libraryId(),
        i.authorId(),
        i.title(),
        i.filename(),
        i.status(),
        i.version(),
        i.byteSize(),
        i.parseState(),
        quote,
        score,
        i.updatedAt(),
        i.authorName(),
        i.fileType(),
        i.validityState(),
        i.folderName(),
        body);
  }

  private String coverage(String actor, List<Long> scope, Set<Long> eligible) {
    var chunks = search.embeddingChunks(actor, scope, 4097);
    if (chunks.size() > 4096) return "INDEX_CAPACITY";
    var indexed = new HashSet<Long>();
    for (var chunk : chunks)
      if (eligible.contains(chunk.documentId())) {
        try {
          cn.zhixu.knowledge.model.EmbeddingVectors.decode(
              SiliconFlowEmbedding.PROFILE, chunk.vector());
          indexed.add(chunk.documentId());
        } catch (IllegalArgumentException corrupt) {
          return "PARTIAL_INDEX";
        }
      }
    if (indexed.isEmpty()) return "NO_CURRENT_INDEX";
    return indexed.containsAll(eligible) ? null : "PARTIAL_INDEX";
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void verifyPage(String actor, List<Long> scope, Map<Long, Long> versions) {
    verifyPage(actor, scope, versions, false);
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void verifyPage(
      String actor, List<Long> scope, Map<Long, Long> versions, boolean includeInactive) {
    if (scope == null
        || scope.size() > 100
        || scope.stream().anyMatch(i -> i == null || i <= 0)
        || scope.stream().distinct().count() != scope.size()
        || versions == null
        || versions.size() > 50
        || (scope.isEmpty() && !versions.isEmpty())
        || versions.entrySet().stream()
            .anyMatch(
                e ->
                    e.getKey() == null
                        || e.getKey() <= 0
                        || e.getValue() == null
                        || e.getValue() < 0)) throw new ApiException(400, "结果核验参数无效");
    user(actor);
    search.verifyRetrievalPage(actor, scope.stream().sorted().toList(), versions, includeInactive);
  }
}
