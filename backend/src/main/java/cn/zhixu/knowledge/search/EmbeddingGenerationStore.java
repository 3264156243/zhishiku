package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.model.EmbeddingProfile;
import cn.zhixu.knowledge.model.EmbeddingVectors;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Internal candidate storage only. No HTTP endpoint, model invocation or active-index switch. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class EmbeddingGenerationStore {
  public record Generation(
      String id,
      long documentId,
      long libraryId,
      long targetVersion,
      long contentRevision,
      long documentVersion,
      EmbeddingProfile profile,
      String profileSha256,
      String planSha256,
      int totalChunks,
      int completedChunks,
      String state,
      long version,
      String integritySha256,
      String appliedBuildId) {}

  private record Chunk(int number, int segment, int start, int end, byte[] vector) {}

  public record Ready(
      HybridAnswerRetrieval.BuildPlan plan, List<float[]> vectors, String integrity) {}

  private final EmbeddingMigrationService migrations;
  private final HybridAnswerRetrieval retrieval;
  private final ContentRepository content;
  private final AccountService accounts;
  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final ObjectMapper mapper;

  public EmbeddingGenerationStore(
      EmbeddingMigrationService migrations,
      HybridAnswerRetrieval retrieval,
      ContentRepository content,
      AccountService accounts,
      JdbcTemplate jdbc,
      AuditService audit,
      ObjectMapper mapper) {
    this.migrations = migrations;
    this.retrieval = retrieval;
    this.content = content;
    this.accounts = accounts;
    this.jdbc = jdbc;
    this.audit = audit;
    this.mapper = mapper;
  }

  public Generation create(String actor, long document, long documentVersion, long targetVersion) {
    var source = content.metadata(document);
    var config = migrations.configuration(actor, source.libraryId());
    content.requireReadable(document, accounts.require(actor).id());
    content.requireWritable(source.libraryId());
    if (config.target().version() == 0 || config.target().version() != targetVersion)
      throw ApiException.conflict();
    var profile = config.target().profile();
    var plan = retrieval.prepareCandidate(actor, document, profile);
    if (plan.documentVersion() != documentVersion) throw ApiException.conflict();
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_generation WHERE document_id=?",
            Integer.class,
            document)
        >= 2) throw new ApiException(409, "每份资料最多保留2个目标代际，请先清理旧候选");
    if (jdbc.queryForObject(
                "SELECT COALESCE(SUM(total_chunks),0) FROM embedding_target_generation WHERE"
                    + " library_id=?",
                Long.class,
                source.libraryId())
            + plan.passages().size()
        > 1024) throw new ApiException(409, "此库目标代际已达1024段预留上限");
    String id = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO"
            + " embedding_target_generation(id,document_id,library_id,target_version,content_revision,document_version,provider,model,dimensions,profile_sha256,plan_sha256,total_chunks,created_by)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        id,
        document,
        source.libraryId(),
        targetVersion,
        plan.contentRevision(),
        documentVersion,
        profile.provider(),
        profile.model(),
        profile.dimensions(),
        profile.identity(),
        digest(plan),
        plan.passages().size(),
        actor);
    audit.record(actor, "EMBEDDING_TARGET_CREATED", "DOCUMENT", document);
    return get(actor, id);
  }

  public Generation get(String actor, String id) {
    var rows =
        jdbc.query(
            "SELECT * FROM embedding_target_generation WHERE id=?",
            (r, n) ->
                new Generation(
                    r.getString("id"),
                    r.getLong("document_id"),
                    r.getLong("library_id"),
                    r.getLong("target_version"),
                    r.getLong("content_revision"),
                    r.getLong("document_version"),
                    new EmbeddingProfile(
                        r.getString("provider"), r.getString("model"), r.getInt("dimensions")),
                    r.getString("profile_sha256"),
                    r.getString("plan_sha256"),
                    r.getInt("total_chunks"),
                    r.getInt("completed_chunks"),
                    r.getString("state"),
                    r.getLong("version"),
                    r.getString("integrity_sha256"),
                    r.getString("applied_build_id")),
            id);
    if (rows.isEmpty()) throw ApiException.hidden();
    var value = rows.getFirst();
    migrations.configuration(actor, value.libraryId());
    content.requireReadable(value.documentId(), accounts.require(actor).id());
    // Re-read after taking the library lock so a concurrent delete cannot yield a stale generation.
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_target_generation WHERE id=?", Integer.class, id)
        != 1) throw ApiException.hidden();
    return jdbc.queryForObject(
                "SELECT version FROM embedding_target_generation WHERE id=?", Long.class, id)
            == value.version()
        ? value
        : get(actor, id);
  }

  public Generation append(
      String actor,
      String id,
      long expectedVersion,
      EmbeddingProfile profile,
      int offset,
      List<float[]> vectors) {
    var generation = get(actor, id);
    content.requireWritable(generation.libraryId());
    var config = migrations.configuration(actor, generation.libraryId());
    var plan = retrieval.prepareCandidate(actor, generation.documentId(), generation.profile());
    if (generation.version() != expectedVersion
        || !generation.state().equals("BUILDING")
        || config.target().version() != generation.targetVersion()
        || !config.target().profile().equals(profile)
        || !generation.profile().equals(profile)
        || !profile.identity().equals(generation.profileSha256())
        || !digest(plan).equals(generation.planSha256())
        || offset != generation.completedChunks()
        || vectors == null
        || vectors.isEmpty()
        || vectors.size() > 32
        || offset < 0
        || offset + vectors.size() > generation.totalChunks()) throw ApiException.conflict();
    var encoded = new ArrayList<byte[]>();
    var existing =
        jdbc.queryForList(
            "SELECT chunk_number,embedding FROM embedding_target_chunk WHERE generation_id=? ORDER"
                + " BY chunk_number",
            id);
    if (existing.size() != offset) throw ApiException.conflict();
    try {
      for (int i = 0; i < existing.size(); i++) {
        if (((Number) existing.get(i).get("chunk_number")).intValue() != i)
          throw ApiException.conflict();
        EmbeddingVectors.decode(profile, (byte[]) existing.get(i).get("embedding"));
      }
    } catch (IllegalArgumentException invalid) {
      throw ApiException.conflict();
    }
    try {
      for (var vector : vectors) encoded.add(EmbeddingVectors.encode(profile, vector));
    } catch (IllegalArgumentException invalid) {
      throw new ApiException(502, "目标向量与代际配置不一致");
    }
    for (int i = 0; i < encoded.size(); i++) {
      var location = plan.passages().get(offset + i).location();
      jdbc.update(
          "INSERT INTO"
              + " embedding_target_chunk(generation_id,document_id,chunk_number,segment_index,start_offset,end_offset,embedding)"
              + " VALUES (?,?,?,?,?,?,?)",
          id,
          generation.documentId(),
          offset + i,
          location.segmentIndex() == null ? -1 : location.segmentIndex(),
          location.start(),
          location.end(),
          encoded.get(i));
    }
    int completed = offset + encoded.size();
    jdbc.update(
        "UPDATE embedding_target_generation SET completed_chunks=?,state=?,version=version+1 WHERE"
            + " id=?",
        completed,
        completed == generation.totalChunks() ? "READY" : "BUILDING",
        id);
    if (completed == generation.totalChunks()) {
      jdbc.update(
          "UPDATE embedding_target_generation SET integrity_sha256=? WHERE id=?",
          integrity(generation, chunks(id)),
          id);
    }
    audit.record(actor, "EMBEDDING_TARGET_BATCH_STORED", "DOCUMENT", generation.documentId());
    return get(actor, id);
  }

  public List<Generation> list(String actor, long document) {
    var source = content.metadata(document);
    migrations.configuration(actor, source.libraryId());
    content.requireReadable(document, accounts.require(actor).id());
    return jdbc
        .queryForList(
            "SELECT id FROM embedding_target_generation WHERE document_id=? ORDER BY created_at"
                + " DESC,id",
            String.class,
            document)
        .stream()
        .map(id -> get(actor, id))
        .toList();
  }

  /**
   * Reconstruct source text only inside a checked worker transaction; never sent to the browser.
   */
  public HybridAnswerRetrieval.BuildPlan plan(String actor, String id) {
    var generation = get(actor, id);
    content.requireWritable(generation.libraryId());
    var config = migrations.configuration(actor, generation.libraryId());
    var plan = retrieval.prepareCandidate(actor, generation.documentId(), generation.profile());
    if (!generation.state().equals("BUILDING")
        || config.target().version() != generation.targetVersion()
        || !config.target().profile().equals(generation.profile())
        || !digest(plan).equals(generation.planSha256())
        || !generation.profile().identity().equals(generation.profileSha256()))
      throw ApiException.conflict();
    return plan;
  }

  /** Same-model candidate verification; old unsealed candidates must be rebuilt explicitly. */
  public Ready ready(String actor, String id) {
    var g = get(actor, id);
    content.requireWritable(g.libraryId());
    var config = migrations.configuration(actor, g.libraryId());
    if (g.integritySha256() == null) throw new ApiException(409, "此候选缺少完整性封存，请清理后重新构建");
    if (!g.state().equals("READY")
        || g.completedChunks() != g.totalChunks()
        || g.integritySha256() == null
        || g.appliedBuildId() != null
        || !g.profile().equals(cn.zhixu.knowledge.model.SiliconFlowEmbedding.PROFILE)
        || !g.profile().equals(config.target().profile())
        || !g.profile().identity().equals(g.profileSha256())
        || g.targetVersion() != config.target().version())
      throw new ApiException(409, "候选未就绪、未封存、已应用或模型配置不兼容，请重新核对");
    var job =
        jdbc.queryForList(
            "SELECT state FROM embedding_target_job WHERE generation_id=?", String.class, id);
    if (job.isEmpty() || !job.getFirst().equals("SUCCEEDED"))
      throw new ApiException(409, "候选尚未完成受控后台构建");
    String creator =
        jdbc.queryForObject(
            "SELECT created_by FROM embedding_target_generation WHERE id=?", String.class, id);
    var original = retrieval.prepareBuild(creator, g.documentId(), null);
    if (!digest(original).equals(g.planSha256())) throw new ApiException(409, "候选来源条件已变化，请重新构建");
    var plan = retrieval.prepareBuild(actor, g.documentId(), null);
    var rows = chunks(id);
    if (rows.size() != g.totalChunks()
        || rows.size() != plan.passages().size()
        || !MessageDigest.isEqual(
            g.integritySha256().getBytes(java.nio.charset.StandardCharsets.UTF_8),
            integrity(g, rows).getBytes(java.nio.charset.StandardCharsets.UTF_8)))
      throw new ApiException(409, "候选完整性校验失败，请重新构建");
    var vectors = new ArrayList<float[]>();
    for (int i = 0; i < rows.size(); i++) {
      var row = rows.get(i);
      var location = plan.passages().get(i).location();
      if (row.number() != i
          || row.segment() != (location.segmentIndex() == null ? -1 : location.segmentIndex())
          || row.start() != location.start()
          || row.end() != location.end()) throw new ApiException(409, "候选原文位置不完整，请重新构建");
      try {
        vectors.add(EmbeddingVectors.decode(g.profile(), row.vector()));
      } catch (IllegalArgumentException invalid) {
        throw new ApiException(409, "候选向量无效，请重新构建");
      }
    }
    return new Ready(plan, List.copyOf(vectors), g.integritySha256());
  }

  private List<Chunk> chunks(String id) {
    return jdbc.query(
        "SELECT chunk_number,segment_index,start_offset,end_offset,embedding FROM"
            + " embedding_target_chunk WHERE generation_id=? ORDER BY chunk_number LIMIT 513",
        (r, n) -> new Chunk(r.getInt(1), r.getInt(2), r.getInt(3), r.getInt(4), r.getBytes(5)),
        id);
  }

  private String integrity(Generation g, List<Chunk> rows) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(
                      mapper.writeValueAsBytes(
                          List.of(
                              g.id(),
                              g.documentId(),
                              g.targetVersion(),
                              g.contentRevision(),
                              g.documentVersion(),
                              g.profileSha256(),
                              g.planSha256(),
                              g.totalChunks(),
                              rows))));
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot seal candidate vectors", failure);
    }
  }

  public void delete(String actor, String id, long expectedVersion) {
    var generation = get(actor, id);
    content.requireWritable(generation.libraryId());
    if (generation.version() != expectedVersion) throw ApiException.conflict();
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_retention_hold WHERE document_id=? AND active=TRUE",
            Integer.class,
            generation.documentId())
        > 0) throw new ApiException(409, "冻结资料禁止清理目标代际");
    jdbc.update("DELETE FROM embedding_target_generation WHERE id=?", id);
    audit.record(actor, "EMBEDDING_TARGET_DELETED", "DOCUMENT", generation.documentId());
  }

  private String digest(HybridAnswerRetrieval.BuildPlan plan) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(plan)));
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot fingerprint target generation", failure);
    }
  }
}
