package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.conversation.CitationLocator;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Bounded same-model whole-library publication using one library lock and one transaction. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class EmbeddingLibrarySwitch {
  public record Item(
      long documentId,
      String title,
      long documentVersion,
      String currentBuildId,
      int currentChunks,
      int targetChunks,
      String action,
      String generationId,
      String reason) {}

  public record Preview(
      long libraryId,
      long targetVersion,
      int eligible,
      int ready,
      int excluded,
      int targetChunks,
      boolean canApply,
      List<String> blockers,
      List<Item> items,
      String token) {}

  public record Applied(long documentId, String buildId) {}

  public record Result(
      long libraryId, long targetVersion, int documents, int targetChunks, List<Applied> indexes) {}

  public record BuildPreview(
      long targetVersion,
      int documents,
      int chunks,
      boolean canSubmit,
      List<String> blockers,
      String token) {}

  public record BuildResult(
      int documents, int chunks, List<EmbeddingTargetJobs.Job> jobs, long batchId) {}

  private record Selected(Item item, EmbeddingCandidateSwitch.Preview preview) {}

  private record Inspection(Preview coverage, List<String> commonBlockers, int physicalChunks) {}

  private record Batch(BuildPreview preview, List<Item> missing) {}

  private record Reservation(long documentId, String generationId, long version, int chunks) {}

  private final EmbeddingMigrationService migrations;
  private final EmbeddingCandidateSwitch switching;
  private final EmbeddingGenerationStore generations;
  private final EmbeddingTargetJobs targetJobs;
  private final EmbeddingBatchHistory batchHistory;
  private final HybridAnswerRetrieval retrieval;
  private final ContentRepository content;
  private final CitationLocator locator;
  private final AccountService accounts;
  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final ObjectMapper mapper;

  public EmbeddingLibrarySwitch(
      EmbeddingMigrationService migrations,
      EmbeddingCandidateSwitch switching,
      EmbeddingGenerationStore generations,
      EmbeddingTargetJobs targetJobs,
      EmbeddingBatchHistory batchHistory,
      HybridAnswerRetrieval retrieval,
      ContentRepository content,
      CitationLocator locator,
      AccountService accounts,
      JdbcTemplate jdbc,
      AuditService audit,
      ObjectMapper mapper) {
    this.migrations = migrations;
    this.switching = switching;
    this.generations = generations;
    this.targetJobs = targetJobs;
    this.batchHistory = batchHistory;
    this.retrieval = retrieval;
    this.content = content;
    this.locator = locator;
    this.accounts = accounts;
    this.jdbc = jdbc;
    this.audit = audit;
    this.mapper = mapper;
  }

  public Preview preview(String actor, long library, long targetVersion) {
    return inspect(actor, library, targetVersion).coverage();
  }

  private Inspection inspect(String actor, long library, long targetVersion) {
    var config =
        migrations.configuration(actor, library); // Locks before inventory and candidate reads.
    if (config.target().version() == 0 || config.target().version() != targetVersion)
      throw ApiException.conflict();
    var operator = accounts.require(actor);
    var ids =
        jdbc.queryForList(
            "SELECT id FROM knowledge_document WHERE library_id=? AND deleted_at IS NULL ORDER BY"
                + " id LIMIT ?",
            Long.class,
            library,
            EmbeddingMigrationService.MAX_DOCUMENTS + 1);
    // Do not return a partial title/count inventory when even one source is unreadable.
    for (long id : ids) content.requireReadable(id, operator.id());
    if (ids.size() > EmbeddingMigrationService.MAX_DOCUMENTS)
      throw new ApiException(409, "整库切换核对最多支持200份资料，请先安排大规模迁移方案");
    var blockers = new ArrayList<String>();
    if (!config.writable()) blockers.add("知识库当前只读，不能切换索引");
    boolean compatible = config.target().profile().equals(SiliconFlowEmbedding.PROFILE);
    if (!compatible) blockers.add("当前仅支持已批准bge-m3／1024维的整库切换");
    var normalJobs =
        jdbc.queryForList(
            "SELECT document_id,run_id,state,version FROM embedding_job WHERE library_id=? ORDER BY"
                + " document_id",
            library);
    var targetJobs =
        jdbc.queryForList(
            "SELECT generation_id,document_id,state,version FROM embedding_target_job WHERE"
                + " library_id=? ORDER BY generation_id",
            library);
    if (jdbc.queryForObject(
                "SELECT COUNT(*) FROM embedding_job WHERE library_id=? AND state IN"
                    + " ('QUEUED','RUNNING','RETRY_WAIT','PAUSED')",
                Integer.class,
                library)
            > 0
        || jdbc.queryForObject(
                "SELECT COUNT(*) FROM embedding_target_job WHERE library_id=? AND state IN"
                    + " ('QUEUED','RUNNING','RETRY_WAIT')",
                Integer.class,
                library)
            > 0) blockers.add("此库仍有未完成索引或目标构建任务，请先等待完成或明确取消");
    var items = new ArrayList<Item>();
    var candidateChecks = new ArrayList<Object>();
    int eligible = 0, ready = 0, excluded = 0, total = 0, oldReplaced = 0;
    for (long id : ids) {
      var source = content.metadata(id);
      var current = retrieval.documentIndex(actor, id);
      int required = current.eligible() ? locator.partition(content.document(id), 513).size() : 0;
      if (required == 0) {
        excluded++;
        items.add(
            new Item(
                id,
                source.title(),
                source.version(),
                current.buildId(),
                current.indexedChunks(),
                0,
                "EXCLUDED",
                null,
                "当前不参与检索，保留现有派生索引"));
        continue;
      }
      eligible++;
      total += required;
      oldReplaced += current.indexedChunks();
      if (required > 512) {
        items.add(
            new Item(
                id,
                source.title(),
                source.version(),
                current.buildId(),
                current.indexedChunks(),
                required,
                "BLOCKED",
                null,
                "超过单资料512段上限，段数为下界"));
        continue;
      }
      var candidates =
          generations.list(actor, id).stream()
              .filter(
                  g ->
                      g.targetVersion() == targetVersion
                          && g.state().equals("READY")
                          && g.appliedBuildId() == null)
              .toList();
      String action, reason, generation = null;
      if (candidates.isEmpty()) {
        action = "MISSING";
        reason = "缺少当前目标的就绪候选，请先完成单资料构建";
      } else if (candidates.size() != 1) {
        action = "AMBIGUOUS";
        reason = "有多份就绪候选，请先清理多余候选，保留需要的一份";
      } else if (!compatible || !config.writable()) {
        action = "BLOCKED";
        reason = "模型或知识库状态不允许切换";
      } else {
        generation = candidates.getFirst().id();
        var check = switching.preview(actor, id, generation);
        candidateChecks.add(check);
        action = check.canApply() ? "READY" : "BLOCKED";
        reason = check.canApply() ? "候选完整性与当前资料核对通过" : String.join("；", check.blockers());
        if (check.canApply()) ready++;
      }
      items.add(
          new Item(
              id,
              source.title(),
              source.version(),
              current.buildId(),
              current.indexedChunks(),
              required,
              action,
              generation,
              reason));
    }
    if (eligible == 0) blockers.add("此库没有需要切换的可检索资料");
    int physical =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_embedding_chunk e JOIN knowledge_document d ON"
                + " d.id=e.document_id WHERE d.library_id=?",
            Integer.class,
            library);
    if (physical - oldReplaced + total > 1024) blockers.add("切换后将超过知识库1024段当前索引上限");
    var commonBlockers = List.copyOf(blockers);
    if (ready != eligible) blockers.add("参与资料尚未被唯一、完整的就绪候选全部覆盖");
    String token =
        hash(
            List.of(
                actor,
                operator.authVersion(),
                library,
                config.target(),
                config.chunking(),
                jdbc.queryForMap("SELECT version,state FROM knowledge_library WHERE id=?", library),
                items,
                candidateChecks,
                normalJobs,
                targetJobs,
                physical,
                blockers));
    var coverage =
        new Preview(
            library,
            targetVersion,
            eligible,
            ready,
            excluded,
            total,
            blockers.isEmpty(),
            List.copyOf(blockers),
            List.copyOf(items),
            token);
    return new Inspection(coverage, commonBlockers, physical);
  }

  private Batch buildPlan(String actor, long library, long targetVersion) {
    var inspection = inspect(actor, library, targetVersion);
    var coverage = inspection.coverage();
    var blockers = new ArrayList<>(inspection.commonBlockers());
    var missing =
        coverage.items().stream().filter(item -> item.action().equals("MISSING")).toList();
    if (coverage.items().stream()
        .anyMatch(item -> Set.of("BLOCKED", "AMBIGUOUS").contains(item.action())))
      blockers.add("存在无法核对或重复的候选，请先在覆盖清单定位并处理");
    if (missing.isEmpty()) blockers.add("没有需要新建的候选");

    var reservations =
        jdbc.query(
            "SELECT document_id,id,version,total_chunks FROM embedding_target_generation"
                + " WHERE library_id=? ORDER BY document_id,id",
            (row, n) ->
                new Reservation(row.getLong(1), row.getString(2), row.getLong(3), row.getInt(4)),
            library);
    var perDocument = new HashMap<Long, Integer>();
    int reserved = 0;
    for (var reservation : reservations) {
      perDocument.merge(reservation.documentId(), 1, Integer::sum);
      reserved += reservation.chunks();
    }
    int chunks = missing.stream().mapToInt(Item::targetChunks).sum();
    if (reserved + chunks > 1024) blockers.add("候选预留将超过知识库1024段上限，请先处理旧候选");
    for (var item : missing) {
      if (perDocument.getOrDefault(item.documentId(), 0) >= 2)
        blockers.add(item.title() + "已有2份候选，请先处理旧候选");
      if (inspection.physicalChunks() - item.currentChunks() + item.targetChunks() > 1024)
        blockers.add(item.title() + "超出单资料构建的库容量限制");
    }
    String token = hash(List.of("candidate-build", coverage.token(), reservations));
    return new Batch(
        new BuildPreview(
            targetVersion,
            missing.size(),
            chunks,
            blockers.isEmpty(),
            List.copyOf(blockers),
            token),
        missing);
  }

  public BuildPreview buildPreview(String actor, long library, long targetVersion) {
    return buildPlan(actor, library, targetVersion).preview();
  }

  public BuildResult submitBuild(String actor, long library, long targetVersion, String token) {
    var plan = buildPlan(actor, library, targetVersion);
    var checked = plan.preview();
    if (!checked.canSubmit() || !sameToken(checked.token(), token))
      throw new ApiException(409, "整库构建条件已变化或存在阻断，请重新核对");
    var jobs = new ArrayList<EmbeddingTargetJobs.Job>();
    for (var item : plan.missing())
      jobs.add(targetJobs.submit(actor, item.documentId(), item.documentVersion(), targetVersion));
    long batchId = batchHistory.record(actor, library, targetVersion, checked.chunks(), jobs);
    audit.record(actor, "LIBRARY_EMBEDDING_CANDIDATES_QUEUED", "LIBRARY", library);
    return new BuildResult(jobs.size(), checked.chunks(), List.copyOf(jobs), batchId);
  }

  public Result apply(String actor, long library, long targetVersion, String token) {
    var checked = preview(actor, library, targetVersion);
    if (!checked.canApply() || !sameToken(checked.token(), token))
      throw new ApiException(409, "整库覆盖或切换条件已变化，请重新核对");
    var selected = new ArrayList<Selected>();
    for (var item : checked.items())
      if (item.action().equals("READY"))
        selected.add(
            new Selected(item, switching.preview(actor, item.documentId(), item.generationId())));
    // Shrink before growth; each document still observes the existing library capacity guard.
    selected.sort(
        Comparator.comparingInt((Selected s) -> s.item().targetChunks() - s.item().currentChunks())
            .thenComparingLong(s -> s.item().documentId()));
    var applied = new ArrayList<Applied>();
    for (var selection : selected) {
      var p = selection.preview();
      switching.apply(
          actor,
          selection.item().documentId(),
          p.generationId(),
          p.generationVersion(),
          p.documentVersion(),
          p.buildId(),
          p.token());
      applied.add(
          new Applied(
              selection.item().documentId(),
              retrieval.documentIndex(actor, selection.item().documentId()).buildId()));
    }
    audit.record(actor, "LIBRARY_EMBEDDING_CANDIDATES_APPLIED", "LIBRARY", library);
    return new Result(
        library, targetVersion, applied.size(), checked.targetChunks(), List.copyOf(applied));
  }

  private static boolean sameToken(String expected, String actual) {
    return actual != null
        && MessageDigest.isEqual(
            expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
  }

  private String hash(Object material) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(material)));
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot fingerprint library switch", failure);
    }
  }
}
