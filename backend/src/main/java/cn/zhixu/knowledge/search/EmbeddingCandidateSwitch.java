package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class EmbeddingCandidateSwitch {
  public record Preview(
      String generationId,
      long generationVersion,
      long documentVersion,
      String buildId,
      int chunks,
      boolean canApply,
      List<String> blockers,
      String token) {}

  private final EmbeddingGenerationStore store;
  private final HybridAnswerRetrieval retrieval;
  private final AccountService accounts;
  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final ObjectMapper mapper;

  public EmbeddingCandidateSwitch(
      EmbeddingGenerationStore store,
      HybridAnswerRetrieval retrieval,
      AccountService accounts,
      JdbcTemplate jdbc,
      AuditService audit,
      ObjectMapper mapper) {
    this.store = store;
    this.retrieval = retrieval;
    this.accounts = accounts;
    this.jdbc = jdbc;
    this.audit = audit;
    this.mapper = mapper;
  }

  public Preview preview(String actor, long document, String id) {
    var g = store.get(actor, id);
    if (g.documentId() != document) throw ApiException.hidden();
    // Validation errors propagate: no cached success can be reused after permissions/configuration
    // change.
    var verified = store.ready(actor, id);
    var current = retrieval.documentIndex(actor, document);
    var blockers = new ArrayList<String>();
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_job WHERE document_id=? AND state IN"
                + " ('QUEUED','RUNNING','RETRY_WAIT','PAUSED')",
            Integer.class,
            document)
        > 0) blockers.add("此资料仍有未完成索引任务，请先取消或等待完成");
    int other =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_embedding_chunk e JOIN knowledge_document d ON"
                + " d.id=e.document_id WHERE d.library_id=? AND d.id<>?",
            Integer.class,
            g.libraryId(),
            document);
    if (other + g.totalChunks() > 1024) blockers.add("切换后将超过知识库1024段上限");
    String token =
        hash(
            List.of(
                actor,
                accounts.require(actor).authVersion(),
                id,
                g.version(),
                verified.integrity(),
                current.documentVersion(),
                Objects.toString(current.buildId(), "missing"),
                verified.plan().chunking(),
                jdbc.queryForList(
                    "SELECT run_id,state,version FROM embedding_job WHERE document_id=?", document),
                jdbc.queryForList(
                    "SELECT state,version FROM embedding_target_job WHERE generation_id=?", id),
                blockers));
    return new Preview(
        id,
        g.version(),
        current.documentVersion(),
        current.buildId(),
        g.totalChunks(),
        blockers.isEmpty(),
        List.copyOf(blockers),
        token);
  }

  public HybridAnswerRetrieval.Indexed apply(
      String actor,
      long document,
      String id,
      long generationVersion,
      long documentVersion,
      String buildId,
      String token) {
    var preview = preview(actor, document, id);
    if (!preview.canApply()
        || preview.generationVersion() != generationVersion
        || preview.documentVersion() != documentVersion
        || !Objects.equals(preview.buildId(), buildId)
        || token == null
        || !MessageDigest.isEqual(
            preview.token().getBytes(StandardCharsets.UTF_8),
            token.getBytes(StandardCharsets.UTF_8))) throw new ApiException(409, "切换条件已变化，请重新核对候选");
    var verified = store.ready(actor, id);
    jdbc.update("DELETE FROM embedding_job_stage WHERE document_id=?", document);
    var indexed = retrieval.publishBuild(verified.plan(), verified.vectors());
    var applied = retrieval.documentIndex(actor, document);
    jdbc.update(
        "UPDATE embedding_target_generation SET"
            + " applied_build_id=?,applied_at=CURRENT_TIMESTAMP(6),version=version+1 WHERE id=?",
        applied.buildId(),
        id);
    audit.record(actor, "EMBEDDING_CANDIDATE_APPLIED", "DOCUMENT", document);
    audit.record(actor, "EMBEDDING_CANDIDATE_APPLY_SOURCE", "EMBEDDING_TARGET", id);
    return indexed;
  }

  private String hash(Object value) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(value)));
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot fingerprint candidate switch", failure);
    }
  }
}
