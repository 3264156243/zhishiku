package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.conversation.CitationLocator;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.model.EmbeddingProfile;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Immutable migration intent and a read-only inventory, never an active model configuration. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class EmbeddingMigrationService {
  public static final int MAX_DOCUMENTS = 200;

  public record Target(
      long version,
      String model,
      int dimensions,
      String createdBy,
      Instant createdAt,
      String provider) {
    public EmbeddingProfile profile() {
      return new EmbeddingProfile(provider, model, dimensions);
    }
  }

  public record Configuration(
      Target target,
      String currentModel,
      int currentDimensions,
      CitationLocator.PartitionPolicy chunking,
      boolean writable,
      String currentProvider,
      boolean targetProbeAvailable,
      boolean targetBuildApproved,
      boolean targetBuildAvailable) {}

  record ProbePlan(String actor, long authVersion, long library, Target target, String attempt) {}

  public record Probe(
      long targetVersion,
      String provider,
      String model,
      int dimensions,
      boolean passed,
      String code,
      Instant checkedAt) {}

  public record RevisionPage(List<Target> items, Long nextBefore) {}

  public record Issue(String code, String message) {}

  public record Item(
      long documentId,
      String title,
      long documentVersion,
      long contentRevision,
      String buildId,
      String action,
      String reason,
      int currentChunks,
      int targetChunks) {}

  public record Preview(
      Target target,
      Instant checkedAt,
      boolean checksPassed,
      List<Issue> blockers,
      int currentChunks,
      int targetChunks,
      boolean estimateComplete,
      Long estimatedVectorBytes,
      int keep,
      int rebuild,
      int build,
      int excluded,
      int blocked,
      List<Item> items,
      String fingerprint) {}

  private final HybridAnswerRetrieval retrieval;
  private final ContentRepository content;
  private final CitationLocator locator;
  private final AccountService accounts;
  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final Clock clock;
  private final SiliconFlowEmbedding embedding;

  public EmbeddingMigrationService(
      HybridAnswerRetrieval retrieval,
      ContentRepository content,
      CitationLocator locator,
      AccountService accounts,
      JdbcTemplate jdbc,
      AuditService audit,
      Clock clock,
      SiliconFlowEmbedding embedding) {
    this.retrieval = retrieval;
    this.content = content;
    this.locator = locator;
    this.accounts = accounts;
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
    this.embedding = embedding;
  }

  private void access(String actor, long library) {
    accounts.requireAdmin(actor);
    content.lock(library);
    if (retrieval.status(actor).testLibraries().stream().noneMatch(item -> item.id() == library))
      throw ApiException.hidden();
    if (!content.canManage(library, accounts.require(actor).id())) throw ApiException.forbidden();
  }

  public Configuration configuration(String actor, long library) {
    access(actor, library);
    return configuration(library);
  }

  private Configuration configuration(long library) {
    var rows =
        jdbc.query(
            "SELECT * FROM embedding_migration_target WHERE library_id=? ORDER BY version_no DESC"
                + " LIMIT 1",
            (row, n) -> target(row),
            library);
    var target =
        rows.isEmpty()
            ? new Target(
                0,
                SiliconFlowEmbedding.MODEL,
                SiliconFlowEmbedding.DIMENSIONS,
                null,
                null,
                SiliconFlowEmbedding.PROVIDER)
            : rows.getFirst();
    boolean primary = target.profile().equals(SiliconFlowEmbedding.PROFILE);
    boolean approved =
        target.version() > 0 && (primary || embedding.approvesCandidate(library, target.profile()));
    boolean build =
        approved
            && (primary
                || jdbc.queryForObject(
                        "SELECT COUNT(*) FROM embedding_migration_probe_receipt WHERE library_id=?"
                            + " AND target_version=? AND passed=TRUE",
                        Integer.class,
                        library,
                        target.version())
                    == 1);
    return new Configuration(
        target,
        SiliconFlowEmbedding.MODEL,
        SiliconFlowEmbedding.DIMENSIONS,
        locator.partitionPolicy(),
        "ACTIVE"
            .equals(
                jdbc.queryForObject(
                    "SELECT state FROM knowledge_library WHERE id=?", String.class, library)),
        SiliconFlowEmbedding.PROVIDER,
        target.version() > 0 && embedding.supportsProbe(target.profile()),
        approved,
        build);
  }

  public Configuration save(
      String actor, long library, long expectedVersion, String model, int dimensions) {
    return save(actor, library, expectedVersion, null, model, dimensions);
  }

  public Configuration save(
      String actor,
      long library,
      long expectedVersion,
      String provider,
      String model,
      int dimensions) {
    access(actor, library);
    content.requireWritable(library);
    if (expectedVersion < 0) throw new ApiException(400, "目标版本无效");
    var current = configuration(library);
    EmbeddingProfile profile;
    try {
      profile =
          new EmbeddingProfile(
              provider == null ? current.target().provider() : provider, model, dimensions);
    } catch (IllegalArgumentException invalid) {
      throw new ApiException(400, "目标提供方、模型名称或维度无效，维度需为128至4096的整数");
    }
    if (current.target().version() != expectedVersion)
      throw new ApiException(409, "迁移目标已更新，请重新载入后保存");
    if (expectedVersion > 0 && current.target().profile().equals(profile)) return current;
    jdbc.update(
        "INSERT INTO"
            + " embedding_migration_target(library_id,version_no,provider,model,dimensions,created_by)"
            + " VALUES (?,?,?,?,?,?)",
        library,
        Math.addExact(expectedVersion, 1),
        profile.provider(),
        profile.model(),
        profile.dimensions(),
        actor);
    audit.record(actor, "EMBEDDING_MIGRATION_TARGET_SAVED", "LIBRARY", library);
    return configuration(library);
  }

  ProbePlan prepareProbe(String actor, long library, long targetVersion) {
    access(actor, library);
    content.requireWritable(library);
    var config = configuration(library);
    if (targetVersion == 0 || config.target().version() != targetVersion)
      throw new ApiException(409, "请重新载入当前迁移目标后核验");
    if (!config.targetProbeAvailable()) throw new ApiException(409, "部署端尚未批准该提供方、模型及维度的接口核验");
    String attempt = UUID.randomUUID().toString();
    if (jdbc.update(
            "UPDATE embedding_migration_probe_receipt SET attempt_id=? WHERE library_id=? AND"
                + " target_version=?",
            attempt,
            library,
            targetVersion)
        == 0)
      jdbc.update(
          "INSERT INTO embedding_migration_probe_receipt(library_id,target_version,attempt_id)"
              + " VALUES(?,?,?)",
          library,
          targetVersion,
          attempt);
    audit.record(actor, "EMBEDDING_MIGRATION_PROBE_STARTED", "LIBRARY", library);
    return new ProbePlan(
        actor, accounts.require(actor).authVersion(), library, config.target(), attempt);
  }

  Probe finishProbe(ProbePlan plan, boolean passed) {
    access(plan.actor(), plan.library());
    content.requireWritable(plan.library());
    if (accounts.require(plan.actor()).authVersion() != plan.authVersion())
      throw ApiException.forbidden();
    var config = configuration(plan.library());
    if (!config.target().equals(plan.target()) || !config.targetProbeAvailable())
      throw new ApiException(409, "核验期间迁移目标或审批范围已变化，请重新核验");
    Instant checkedAt = Instant.now(clock);
    if (jdbc.update(
            "UPDATE embedding_migration_probe_receipt SET passed=?,checked_at=?"
                + " WHERE library_id=? AND target_version=? AND attempt_id=?",
            passed,
            java.sql.Timestamp.from(checkedAt),
            plan.library(),
            plan.target().version(),
            plan.attempt())
        != 1) throw new ApiException(409, "已开始更新的接口核验，请以最近一次结果为准");
    audit.record(
        plan.actor(),
        passed ? "EMBEDDING_MIGRATION_PROBE_PASSED" : "EMBEDDING_MIGRATION_PROBE_FAILED",
        "LIBRARY",
        plan.library());
    var target = config.target();
    return new Probe(
        target.version(),
        target.provider(),
        target.model(),
        target.dimensions(),
        passed,
        passed ? "MODEL_CONTRACT_OK" : "MODEL_CONTRACT_FAILED",
        checkedAt);
  }

  public RevisionPage history(String actor, long library, Long before) {
    access(actor, library);
    if (before != null && before <= 0) throw new ApiException(400, "配置历史游标无效");
    var args = new ArrayList<Object>();
    args.add(library);
    if (before != null) args.add(before);
    var rows =
        jdbc.query(
            "SELECT * FROM embedding_migration_target WHERE library_id=?"
                + (before == null ? "" : " AND version_no<?")
                + " ORDER BY version_no DESC LIMIT 21",
            (row, n) -> target(row),
            args.toArray());
    var items = List.copyOf(rows.subList(0, Math.min(rows.size(), 20)));
    return new RevisionPage(items, rows.size() > 20 ? items.getLast().version() : null);
  }

  /** The report is point-in-time information. There is deliberately no switch/execute endpoint. */
  public Preview preview(String actor, long library, long expectedVersion) {
    access(actor, library);
    var config = configuration(library);
    var target = config.target();
    if (target.version() == 0 || target.version() != expectedVersion)
      throw new ApiException(409, "请先保存当前迁移目标，配置变化后需重新核对");
    var ids =
        jdbc.queryForList(
            "SELECT id FROM knowledge_document WHERE library_id=? AND deleted_at IS NULL ORDER BY"
                + " id LIMIT 201",
            Long.class,
            library);
    // Fail the entire inventory before returning any title/count if any source is unreadable.
    long user = accounts.require(actor).id();
    for (long id : ids) content.requireReadable(id, user);
    if (ids.size() > MAX_DOCUMENTS) throw new ApiException(409, "当前迁移预检最多支持200份资料，请先安排大规模迁移方案");
    var blockers = new ArrayList<Issue>();
    boolean sameProfile = target.profile().equals(SiliconFlowEmbedding.PROFILE);
    if (!sameProfile)
      blockers.add(
          config.targetBuildAvailable()
              ? new Issue("TARGET_BUILD_ONLY", "目标可构建独立候选，查询与切换仍使用当前运行模型")
              : config.targetProbeAvailable()
                  ? new Issue("TARGET_PROBE_ONLY", "目标仅获准核验接口，候选构建和查询尚未接入")
                  : new Issue("TARGET_NOT_CONNECTED", "目标提供方、模型或维度尚未接入当前嵌入服务"));
    if (target.dimensions() > 1024)
      blockers.add(new Issue("VECTOR_STORAGE_LIMIT", "目标维度超出当前1024维索引存储上限，需要先升级向量存储结构"));
    if (!"ACTIVE"
        .equals(
            jdbc.queryForObject(
                "SELECT state FROM knowledge_library WHERE id=?", String.class, library)))
      blockers.add(new Issue("LIBRARY_READ_ONLY", "知识库当前为只读状态，恢复活动状态后才能准备迁移"));
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_job WHERE library_id=? AND state IN"
                + " ('QUEUED','RUNNING','RETRY_WAIT','PAUSED')",
            Integer.class,
            library)
        > 0) blockers.add(new Issue("ACTIVE_JOBS", "此库仍有未完成索引任务，请等待完成或明确取消后重新核对"));
    var items = new ArrayList<Item>();
    int currentChunks = 0,
        targetChunks = 0,
        keep = 0,
        rebuild = 0,
        build = 0,
        excluded = 0,
        blocked = 0;
    for (long id : ids) {
      var source = content.metadata(id);
      var index = retrieval.documentIndex(actor, id);
      currentChunks += index.indexedChunks();
      String action, reason;
      int required = 0;
      if (!index.eligible()) {
        action = "EXCLUDED";
        reason = "资料当前不满足有效发布与索引条件";
        excluded++;
      } else {
        required =
            locator
                .partition(content.document(id), HybridAnswerRetrieval.MAX_DOCUMENT_CHUNKS + 1)
                .size();
        if (required == 0) {
          action = "EXCLUDED";
          reason = "资料没有可索引正文";
          excluded++;
        } else if (required > HybridAnswerRetrieval.MAX_DOCUMENT_CHUNKS) {
          action = "BLOCKED";
          reason = "当前切分超过单资料512段上限";
          blocked++;
        } else if (index.indexedChunks() == 0) {
          action = "BUILD";
          reason = "尚未建立向量索引";
          build++;
        } else if (sameProfile
            && index.publication() != null
            && Objects.equals(index.indexedRevision(), index.contentRevision())
            && target.model().equals(index.publication().model())
            && target.dimensions() == index.publication().dimensions()
            && Objects.equals(index.publication().chunking(), config.chunking())
            && index.indexedChunks() == required) {
          action = "KEEP";
          reason = "正文、模型、维度与当前切分策略一致";
          keep++;
        } else {
          action = "REBUILD";
          reason = "正文、模型、维度或切分策略不同，或原索引策略未知";
          rebuild++;
        }
      }
      targetChunks += required;
      items.add(
          new Item(
              id,
              source.title(),
              source.version(),
              source.contentRevision(),
              index.buildId(),
              action,
              reason,
              index.indexedChunks(),
              required));
    }
    if (blocked > 0) blockers.add(new Issue("DOCUMENT_CHUNK_LIMIT", "存在超过单资料切分上限的资料，需要先处理正文或切分策略"));
    if (targetChunks > 1024)
      blockers.add(new Issue("LIBRARY_CHUNK_LIMIT", "预计目标索引超过每库1024段上限，需要先调整容量方案"));
    // No source text, embeddings, credentials, service URL, or persisted document inventory.
    String material =
        library
            + ":"
            + target.version()
            + ":"
            + target.profile().identity()
            + ":"
            + config.chunking()
            + ":"
            + items
            + ":"
            + blockers;
    String fingerprint;
    try {
      fingerprint =
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(material.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
    return new Preview(
        target,
        Instant.now(clock),
        blockers.isEmpty(),
        List.copyOf(blockers),
        currentChunks,
        targetChunks,
        blocked == 0,
        blocked == 0 ? (long) targetChunks * target.dimensions() * Float.BYTES : null,
        keep,
        rebuild,
        build,
        excluded,
        blocked,
        List.copyOf(items),
        fingerprint);
  }

  private Target target(java.sql.ResultSet row) throws java.sql.SQLException {
    return new Target(
        row.getLong("version_no"),
        row.getString("model"),
        row.getInt("dimensions"),
        row.getString("created_by"),
        row.getTimestamp("created_at").toInstant(),
        row.getString("provider"));
  }
}
