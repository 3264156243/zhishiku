package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.LibraryMembershipSql;
import cn.zhixu.knowledge.conversation.CitationLocator;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.model.EmbeddingVectors;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class HybridAnswerRetrieval {
  public record TrialLibrary(long id, String name) {}

  public record Status(
      Long testLibraryId,
      String model,
      boolean configured,
      List<TrialLibrary> testLibraries,
      CitationLocator.PartitionPolicy chunking,
      boolean librarySnapshotsAvailable) {}

  public record DocumentIndex(
      long documentVersion,
      long contentRevision,
      Long indexedRevision,
      String buildId,
      int indexedChunks,
      String state,
      boolean eligible,
      Publication publication,
      Boolean chunkingMatchesCurrent) {}

  public record Publication(
      long id,
      String buildId,
      long documentVersion,
      long contentRevision,
      String model,
      int dimensions,
      int indexedChunks,
      CitationLocator.PartitionPolicy chunking,
      java.time.Instant publishedAt,
      boolean current) {}

  public record PublicationPage(List<Publication> items, Long nextBefore) {}

  public record IndexChange(long documentVersion, String buildId) {}

  public record BuildPlan(
      String actor,
      long authVersion,
      long documentId,
      long libraryId,
      long documentVersion,
      long contentRevision,
      String buildId,
      CitationLocator.PartitionPolicy chunking,
      cn.zhixu.knowledge.model.EmbeddingProfile profile,
      List<CitationLocator.Capture> passages) {}

  private record StoredIndex(Long revision, String buildId, int chunks) {}

  public record Indexed(long documentId, long contentRevision, int indexedChunks) {}

  public record Match(
      long id,
      long libraryId,
      long version,
      String title,
      String snippet,
      Integer segment,
      int start,
      int end) {}

  public record Result(List<Match> items, long total, String strategy) {}

  public record QueryPlan(
      String actor,
      String question,
      List<Long> scopes,
      List<Long> declaredScopes,
      String mode,
      List<Long> approvedLibraries,
      cn.zhixu.knowledge.model.EmbeddingProfile profile,
      boolean enabled) {}

  public record QueryVector(QueryPlan plan, float[] vector) {}

  private record Scored(Match match, double score) {}

  public static final int MAX_DOCUMENT_CHUNKS = 512;
  private static final int MAX_LIBRARY_CHUNKS = 1024;
  private static final double MIN_SIMILARITY = 0.55;
  private static final int RRF_K = 60;
  private final SiliconFlowEmbedding embedding;
  private final FulltextSearchService search;
  private final ContentRepository content;
  private final CitationLocator citations;
  private final AccountService accounts;
  private final AuditService audit;
  private final JdbcTemplate jdbc;
  private final org.springframework.transaction.support.TransactionTemplate transaction;

  public HybridAnswerRetrieval(
      SiliconFlowEmbedding embedding,
      FulltextSearchService search,
      ContentRepository content,
      CitationLocator citations,
      AccountService accounts,
      AuditService audit,
      JdbcTemplate jdbc,
      org.springframework.transaction.PlatformTransactionManager manager) {
    this.embedding = embedding;
    this.search = search;
    this.content = content;
    this.citations = citations;
    this.accounts = accounts;
    this.audit = audit;
    this.jdbc = jdbc;
    transaction = new org.springframework.transaction.support.TransactionTemplate(manager);
    transaction.setIsolationLevel(
        org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public Status status(String actor) {
    accounts.requireAdmin(actor);
    var libraries = embedding.libraries();
    if (libraries.isEmpty())
      return new Status(
          null, SiliconFlowEmbedding.MODEL, false, List.of(), citations.partitionPolicy(), false);
    long user = accounts.require(actor).id();
    var parameters = new ArrayList<Object>();
    parameters.add(user);
    parameters.add(user);
    parameters.addAll(libraries);
    String markers = String.join(",", Collections.nCopies(libraries.size(), "?"));
    var visible =
        jdbc.query(
            "SELECT l.id,l.name FROM knowledge_library l JOIN "
                + LibraryMembershipSql.FOR_USER
                + " m ON m.library_id=l.id WHERE l.state<>'DELETED' AND l.id IN ("
                + markers
                + ") ORDER BY l.name,l.id",
            (row, index) -> new TrialLibrary(row.getLong(1), row.getString(2)),
            parameters.toArray());
    return new Status(
        visible.size() == 1 ? visible.getFirst().id() : null,
        SiliconFlowEmbedding.MODEL,
        true,
        visible,
        citations.partitionPolicy(),
        true);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public DocumentIndex documentIndex(String actor, long id) {
    var document = lockManagedDocument(actor, id);
    var stored = storedIndex(id);
    var publication = currentPublication(id, stored);
    boolean eligible = search.eligibleForEmbedding(actor, document.libraryId(), id);
    String state =
        stored.chunks() == 0
            ? "MISSING"
            : stored.revision() != document.contentRevision()
                ? "STALE"
                : eligible ? "READY" : "INACTIVE";
    return new DocumentIndex(
        document.version(),
        document.contentRevision(),
        stored.revision(),
        stored.buildId(),
        stored.chunks(),
        state,
        eligible,
        publication,
        publication == null
            ? null
            : Objects.equals(publication.chunking(), citations.partitionPolicy()));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public PublicationPage publications(String actor, long id, Long before) {
    lockManagedDocument(actor, id);
    if (before != null && before <= 0) throw new ApiException(400, "发布记录游标无效");
    var stored = storedIndex(id);
    var values = new ArrayList<Object>();
    values.add(id);
    if (before != null) values.add(before);
    var rows =
        jdbc.query(
            "SELECT * FROM embedding_index_publication WHERE document_id=?"
                + (before == null ? "" : " AND id<?")
                + " ORDER BY id DESC LIMIT 21",
            (row, index) -> publication(row, stored),
            values.toArray());
    boolean more = rows.size() > 20;
    var items = List.copyOf(rows.subList(0, Math.min(20, rows.size())));
    return new PublicationPage(items, more ? items.getLast().id() : null);
  }

  private Publication currentPublication(long document, StoredIndex stored) {
    if (stored.chunks() == 0) return null;
    var rows =
        jdbc.query(
            "SELECT * FROM embedding_index_publication WHERE document_id=? AND build_id=?",
            (row, index) -> publication(row, stored),
            document,
            stored.buildId());
    return rows.size() == 1 && rows.getFirst().current() ? rows.getFirst() : null;
  }

  private Publication publication(java.sql.ResultSet row, StoredIndex stored)
      throws java.sql.SQLException {
    long revision = row.getLong("content_revision");
    int chunks = row.getInt("chunk_count");
    String build = row.getString("build_id");
    return new Publication(
        row.getLong("id"),
        build,
        row.getLong("document_version"),
        revision,
        row.getString("model"),
        row.getInt("dimensions"),
        chunks,
        new CitationLocator.PartitionPolicy(
            row.getString("chunk_algorithm"),
            row.getInt("chunk_max_code_points"),
            row.getInt("chunk_min_boundary_code_points")),
        row.getTimestamp("published_at").toInstant(),
        Objects.equals(build, stored.buildId())
            && Objects.equals(revision, stored.revision())
            && chunks == stored.chunks());
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void remove(String actor, long id, IndexChange expected) {
    var document = lockManagedDocument(actor, id);
    var stored = storedIndex(id);
    requireCurrent(document, stored, expected);
    jdbc.update(
        "UPDATE embedding_job SET"
            + " state='CANCELLED',version=version+1,lease_token=NULL,lease_until=NULL,error_code=NULL"
            + " WHERE document_id=? AND state IN ('QUEUED','RUNNING','RETRY_WAIT','PAUSED')",
        id);
    jdbc.update("DELETE FROM embedding_job_stage WHERE document_id=?", id);
    jdbc.update(
        "UPDATE embedding_job SET completed_chunks=0 WHERE document_id=? AND state='CANCELLED'",
        id);
    if (stored.chunks() == 0) return;
    jdbc.update("DELETE FROM document_embedding_chunk WHERE document_id=?", id);
    audit.record(actor, "DOCUMENT_EMBEDDING_REMOVED", "DOCUMENT", id);
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
  public Indexed index(String actor, long id, IndexChange expected) {
    var plan = transaction.execute(status -> prepareBuild(actor, id, expected));
    var vectors = new ArrayList<float[]>();
    for (int offset = 0;
        offset < plan.passages().size();
        offset += SiliconFlowEmbedding.MAX_BATCH) {
      transaction.executeWithoutResult(status -> validateBuild(plan));
      vectors.addAll(
          executeBatch(
              plan,
              offset,
              Math.min(SiliconFlowEmbedding.MAX_BATCH, plan.passages().size() - offset)));
    }
    return transaction.execute(status -> publishBuild(plan, vectors));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = ApiException.class)
  public BuildPlan prepareBuild(String actor, long id, IndexChange expected) {
    return prepareBuild(actor, id, expected, SiliconFlowEmbedding.PROFILE);
  }

  // Candidate storage has a separate reservation limit for an alternate model.
  @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = ApiException.class)
  BuildPlan prepareCandidate(
      String actor, long id, cn.zhixu.knowledge.model.EmbeddingProfile profile) {
    return prepareBuild(actor, id, null, profile);
  }

  private BuildPlan prepareBuild(
      String actor,
      long id,
      IndexChange expected,
      cn.zhixu.knowledge.model.EmbeddingProfile profile) {
    var metadata = lockManagedDocument(actor, id);
    long library = metadata.libraryId();
    if (!search.eligibleForEmbedding(actor, library, id)) throw ApiException.hidden();
    if (expected != null) requireCurrent(metadata, storedIndex(id), expected);
    var document = content.document(id);
    var passages = citations.partition(document, MAX_DOCUMENT_CHUNKS + 1);
    if (passages.isEmpty() || passages.size() > MAX_DOCUMENT_CHUNKS)
      throw new ApiException(409, "向量检索试用仅支持有正文且切分后不超过512段的资料");
    if (profile.equals(SiliconFlowEmbedding.PROFILE)) {
      int otherChunks =
          jdbc.queryForObject(
              """
              SELECT COUNT(*) FROM document_embedding_chunk e JOIN knowledge_document d
              ON e.document_id=d.id WHERE d.library_id=? AND d.id<>?
              """,
              Integer.class,
              library,
              id);
      if (otherChunks + passages.size() > MAX_LIBRARY_CHUNKS)
        throw new ApiException(409, "向量检索试用库已达1024个片段上限");
    }
    var account = accounts.require(actor);
    return new BuildPlan(
        actor,
        account.authVersion(),
        id,
        library,
        metadata.version(),
        metadata.contentRevision(),
        storedIndex(id).buildId(),
        citations.partitionPolicy(),
        profile,
        List.copyOf(passages));
  }

  /** Compatibility utility; the persistent worker checkpoints each batch separately. */
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
  public List<float[]> executeBuild(BuildPlan plan) {
    var vectors = new ArrayList<float[]>();
    for (int offset = 0;
        offset < plan.passages().size();
        offset += SiliconFlowEmbedding.MAX_BATCH) {
      vectors.addAll(
          executeBatch(
              plan,
              offset,
              Math.min(SiliconFlowEmbedding.MAX_BATCH, plan.passages().size() - offset)));
    }
    return List.copyOf(vectors);
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
  public List<float[]> executeBatch(BuildPlan plan, int offset, int count) {
    requireProfile(plan.profile());
    if (offset < 0
        || count < 1
        || count > SiliconFlowEmbedding.MAX_BATCH
        || offset + count > plan.passages().size()) throw ApiException.conflict();
    List<float[]> vectors;
    try {
      vectors =
          embedding.embed(
              plan.passages().subList(offset, offset + count).stream()
                  .map(CitationLocator.Capture::quote)
                  .toList());
    } catch (SiliconFlowEmbedding.Unavailable failure) {
      throw new ApiException(502, "向量模型暂不可用，原索引已保留");
    }
    validateVectors(vectors, count);
    return vectors;
  }

  static void validateVectors(List<float[]> vectors, int count) {
    if (vectors == null || vectors.size() != count) throw new ApiException(502, "向量模型返回无效，原索引已保留");
    for (var vector : vectors) {
      try {
        EmbeddingVectors.requireUnit(SiliconFlowEmbedding.PROFILE, vector);
      } catch (IllegalArgumentException invalid) {
        throw new ApiException(502, "向量模型返回无效，原索引已保留");
      }
    }
  }

  @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = ApiException.class)
  public void validateBuild(BuildPlan plan) {
    requireProfile(plan.profile());
    if (!Objects.equals(plan.chunking(), citations.partitionPolicy()))
      throw new ApiException(409, "切分策略已变化，请重新提交索引任务");
    var document = lockManagedDocument(plan.actor(), plan.documentId());
    content.requireWritable(plan.libraryId());
    if (document.libraryId() != plan.libraryId()
        || accounts.require(plan.actor()).authVersion() != plan.authVersion()
        || document.contentRevision() != plan.contentRevision()) throw ApiException.conflict();
    requireCurrent(
        document,
        storedIndex(plan.documentId()),
        new IndexChange(plan.documentVersion(), plan.buildId()));
    if (!search.eligibleForEmbedding(plan.actor(), plan.libraryId(), plan.documentId()))
      throw ApiException.hidden();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Indexed publishBuild(BuildPlan plan, List<float[]> vectors) {
    String actor = plan.actor();
    long id = plan.documentId();
    long library = plan.libraryId();
    validateBuild(plan);
    var document = content.metadata(id);
    var passages = plan.passages();
    validateVectors(vectors, passages.size());
    int otherChunks =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_embedding_chunk e JOIN knowledge_document d ON"
                + " e.document_id=d.id WHERE d.library_id=? AND d.id<>?",
            Integer.class,
            library,
            id);
    if (otherChunks + passages.size() > MAX_LIBRARY_CHUNKS)
      throw new ApiException(409, "向量检索试用库已达1024个片段上限");
    jdbc.update("DELETE FROM document_embedding_chunk WHERE document_id=?", id);
    String buildId = UUID.randomUUID().toString();
    for (int i = 0; i < passages.size(); i++) {
      var location = passages.get(i).location();
      var bytes = EmbeddingVectors.encode(SiliconFlowEmbedding.PROFILE, vectors.get(i));
      jdbc.update(
          "INSERT INTO"
              + " document_embedding_chunk(document_id,chunk_number,content_revision,segment_index,start_offset,end_offset,embedding,build_id)"
              + " VALUES (?,?,?,?,?,?,?,?)",
          id,
          i,
          document.contentRevision(),
          location.segmentIndex() == null ? -1 : location.segmentIndex(),
          location.start(),
          location.end(),
          bytes,
          buildId);
    }
    jdbc.update(
        "INSERT INTO"
            + " embedding_index_publication(document_id,build_id,document_version,content_revision,model,dimensions,chunk_count,chunk_algorithm,chunk_max_code_points,chunk_min_boundary_code_points)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?)",
        id,
        buildId,
        document.version(),
        document.contentRevision(),
        SiliconFlowEmbedding.MODEL,
        SiliconFlowEmbedding.DIMENSIONS,
        passages.size(),
        plan.chunking().algorithm(),
        plan.chunking().maxCodePoints(),
        plan.chunking().minimumBoundaryCodePoints());
    audit.record(actor, "DOCUMENT_EMBEDDING_INDEXED", "DOCUMENT", id);
    return new Indexed(id, document.contentRevision(), passages.size());
  }

  private ContentRepository.Document lockManagedDocument(String actor, long id) {
    accounts.requireAdmin(actor);
    var libraries = embedding.libraries();
    if (libraries.isEmpty()) throw new ApiException(409, "试用库尚未配置向量模型");
    var document = content.metadata(id);
    if (!libraries.contains(document.libraryId())) throw ApiException.hidden();
    content.lock(document.libraryId());
    var current = content.metadata(id);
    if (current.libraryId() != document.libraryId()) throw ApiException.hidden();
    content.requireReadable(id, accounts.require(actor).id());
    return current;
  }

  private StoredIndex storedIndex(long document) {
    return jdbc.queryForObject(
        """
        SELECT MIN(content_revision) AS revision, MIN(build_id) AS build_id, COUNT(*) AS chunks
        FROM document_embedding_chunk WHERE document_id=?
        """,
        (row, index) -> {
          int chunks = row.getInt("chunks");
          String build = row.getString("build_id");
          return new StoredIndex(
              row.getObject("revision", Long.class),
              chunks > 0 && build == null ? "legacy" : build,
              chunks);
        },
        document);
  }

  private static void requireCurrent(
      ContentRepository.Document document, StoredIndex stored, IndexChange expected) {
    if (document.version() != expected.documentVersion()
        || !Objects.equals(stored.buildId(), expected.buildId()))
      throw new ApiException(409, "资料或索引状态已更新，请刷新后重试");
  }

  public List<Match> semanticMatches(
      String actor,
      String question,
      List<Long> scopes,
      List<Long> declaredScopes,
      String mode,
      boolean webRequest) {
    var plan = prepareQuery(actor, question, scopes, declaredScopes, mode, webRequest);
    if (!plan.enabled()) return List.of();
    // Legacy in-process/API path remains separate from the staged web orchestration.
    return matchesForQuery(actor, plan, executeQuery(plan));
  }

  public QueryPlan prepareQuery(
      String actor,
      String question,
      List<Long> scopes,
      List<Long> declaredScopes,
      String mode,
      boolean webRequest) {
    var approved = embedding.libraries();
    boolean enabled =
        webRequest
            && !scopes.isEmpty()
            && mode.equals("fulltext")
            && approved.containsAll(scopes)
            && approved.containsAll(declaredScopes)
            && !search.embeddingChunks(actor, scopes, 1).isEmpty();
    return new QueryPlan(
        actor,
        question,
        List.copyOf(scopes),
        List.copyOf(declaredScopes),
        mode,
        List.copyOf(approved),
        SiliconFlowEmbedding.PROFILE,
        enabled);
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
  public QueryVector executeQuery(QueryPlan plan) {
    requireProfile(plan.profile());
    if (!plan.enabled()) return new QueryVector(plan, null);
    cn.zhixu.knowledge.conversation.GenerationControl.check();
    float[] vector;
    try {
      vector = embedding.embed(List.of(plan.question())).getFirst();
    } catch (SiliconFlowEmbedding.Unavailable unavailable) {
      // A simultaneous stop or identity change takes precedence over keyword fallback.
      cn.zhixu.knowledge.conversation.GenerationControl.check();
      return new QueryVector(plan, null);
    }
    cn.zhixu.knowledge.conversation.GenerationControl.check();
    return new QueryVector(plan, vector);
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
  public List<QueryVector> executeQueries(List<QueryPlan> plans) {
    if (plans.size() > 3) throw ApiException.conflict();
    if (plans.isEmpty()) return List.of();
    if (plans.size() == 1) return List.of(executeQuery(plans.getFirst()));
    var first = plans.getFirst();
    for (var plan : plans) {
      requireProfile(plan.profile());
      if (!plan.actor().equals(first.actor())
          || !plan.scopes().equals(first.scopes())
          || !plan.declaredScopes().equals(first.declaredScopes())
          || plan.enabled() != first.enabled()
          || !currentApproval(plan)) throw ApiException.conflict();
    }
    if (!first.enabled()) return plans.stream().map(plan -> new QueryVector(plan, null)).toList();
    cn.zhixu.knowledge.conversation.GenerationControl.check();
    try {
      var vectors = embedding.embed(plans.stream().map(QueryPlan::question).toList());
      cn.zhixu.knowledge.conversation.GenerationControl.check();
      if (vectors.size() != plans.size()) throw ApiException.conflict();
      var result = new ArrayList<QueryVector>(plans.size());
      for (int index = 0; index < plans.size(); index++)
        result.add(new QueryVector(plans.get(index), vectors.get(index)));
      return List.copyOf(result);
    } catch (SiliconFlowEmbedding.Unavailable unavailable) {
      cn.zhixu.knowledge.conversation.GenerationControl.check();
      return plans.stream().map(plan -> new QueryVector(plan, null)).toList();
    }
  }

  public boolean currentApproval(QueryPlan plan) {
    return SiliconFlowEmbedding.PROFILE.equals(plan.profile())
        && plan.approvedLibraries().equals(embedding.libraries());
  }

  private static void requireProfile(cn.zhixu.knowledge.model.EmbeddingProfile profile) {
    if (!SiliconFlowEmbedding.PROFILE.equals(profile))
      throw new ApiException(409, "向量模型配置已变化，请重新发起任务或查询");
  }

  public List<Match> matchesForQuery(String actor, QueryPlan plan, QueryVector result) {
    if (!actor.equals(plan.actor()) || !plan.equals(result.plan())) throw ApiException.hidden();
    if (!currentApproval(plan)) throw ApiException.conflict();
    if (!plan.enabled() || result.vector() == null) return List.of();
    var scopes = plan.scopes();
    int limit = MAX_LIBRARY_CHUNKS * scopes.size();
    var candidates = search.embeddingChunks(actor, scopes, limit + 1);
    if (candidates.isEmpty() || candidates.size() > limit) return List.of();
    float[] query = result.vector();
    try {
      EmbeddingVectors.requireUnit(SiliconFlowEmbedding.PROFILE, query);
    } catch (IllegalArgumentException invalid) {
      throw ApiException.conflict();
    }
    var best = new LinkedHashMap<Long, Scored>();
    for (var candidate : candidates) {
      double score;
      try {
        score =
            EmbeddingVectors.similarity(
                SiliconFlowEmbedding.PROFILE,
                query,
                SiliconFlowEmbedding.PROFILE,
                candidate.vector());
      } catch (IllegalArgumentException invalid) {
        continue;
      }
      if (!Double.isFinite(score) || score < MIN_SIMILARITY) continue;
      var previous = best.get(candidate.documentId());
      if (previous == null || score > previous.score()) {
        best.put(
            candidate.documentId(),
            new Scored(
                new Match(
                    candidate.documentId(),
                    candidate.libraryId(),
                    candidate.version(),
                    candidate.title(),
                    "",
                    candidate.segment(),
                    candidate.start(),
                    candidate.end()),
                score));
      }
    }
    return best.values().stream()
        .sorted(Comparator.comparingDouble(Scored::score).reversed())
        .map(Scored::match)
        .toList();
  }

  public Result combine(
      List<Match> semantic, FulltextSearchService.Result keyword, int topK, String mode) {
    List<Match> lexical =
        keyword.items().stream()
            .map(
                item ->
                    new Match(
                        item.id(),
                        item.libraryId(),
                        item.version(),
                        item.title(),
                        item.snippet(),
                        null,
                        0,
                        0))
            .toList();
    var baseline =
        new Result(
            lexical,
            keyword.total(),
            mode.equals("exact") ? "authorized-exact-v1" : "authorized-keyword-v1");
    if (semantic.isEmpty()) return baseline;
    var semanticTop = semantic.stream().limit(topK).toList();
    var fused = new LinkedHashMap<Long, Match>();
    var ranks = new HashMap<Long, Double>();
    addRanks(lexical, fused, ranks);
    addRanks(semanticTop, fused, ranks);
    var ranked =
        fused.values().stream()
            .sorted(Comparator.comparingDouble((Match m) -> ranks.get(m.id())).reversed())
            .limit(topK)
            .toList();
    return new Result(ranked, fused.size(), "authorized-hybrid-v1");
  }

  private static void addRanks(
      List<Match> items, LinkedHashMap<Long, Match> fused, HashMap<Long, Double> ranks) {
    for (int i = 0; i < items.size(); i++) {
      var item = items.get(i);
      fused.put(item.id(), item);
      ranks.merge(item.id(), 1.0 / (RRF_K + i + 1), Double::sum);
    }
  }
}
