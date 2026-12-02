package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.conversation.CitationLocator;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Manual, bounded copies of a known published generation. Never grants content access. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class EmbeddingSnapshotService {
  public static final int MAX_SNAPSHOTS = 10;

  public record Snapshot(
      String id,
      String sourceBuildId,
      long documentVersion,
      long contentRevision,
      String model,
      int dimensions,
      int indexedChunks,
      CitationLocator.PartitionPolicy chunking,
      Instant createdAt) {}

  public record Preview(
      Snapshot snapshot,
      boolean canRestore,
      List<String> blockers,
      boolean chunkingMatchesCurrent,
      long documentVersion,
      String buildId,
      String token) {}

  private record Chunk(int number, int segment, int start, int end, byte[] vector) {}

  private record Stored(Snapshot metadata, String digest) {}

  private final HybridAnswerRetrieval retrieval;
  private final ContentRepository content;
  private final CitationLocator locator;
  private final JdbcTemplate jdbc;
  private final AuditService audit;

  public EmbeddingSnapshotService(
      HybridAnswerRetrieval retrieval,
      ContentRepository content,
      CitationLocator locator,
      JdbcTemplate jdbc,
      AuditService audit) {
    this.retrieval = retrieval;
    this.content = content;
    this.locator = locator;
    this.jdbc = jdbc;
    this.audit = audit;
  }

  public List<Snapshot> list(String actor, long document) {
    retrieval.documentIndex(
        actor, document); // Holds the same library lock through this transaction.
    return jdbc.query(
        "SELECT * FROM embedding_index_snapshot WHERE document_id=? ORDER BY created_at DESC,id"
            + " DESC LIMIT 10",
        (row, n) -> stored(row).metadata(),
        document);
  }

  public Snapshot create(String actor, long document, HybridAnswerRetrieval.IndexChange expected) {
    var current = retrieval.documentIndex(actor, document);
    writable(document);
    requireExpected(current, expected);
    if (!current.eligible() || !"READY".equals(current.state()) || current.publication() == null)
      throw new ApiException(409, "只有版本一致且已记录发布策略的有效索引可以创建快照，请先重建索引");
    var existing =
        jdbc.query(
            "SELECT * FROM embedding_index_snapshot WHERE document_id=? AND source_build_id=?",
            (row, n) -> stored(row),
            document,
            current.buildId());
    if (!existing.isEmpty()) return existing.getFirst().metadata();
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_index_snapshot WHERE document_id=?",
            Integer.class,
            document)
        >= MAX_SNAPSHOTS) throw new ApiException(409, "此资料已达10份手动快照保护上限，请联系管理员安排保留治理");
    var p = current.publication();
    var snapshot =
        new Snapshot(
            UUID.randomUUID().toString(),
            p.buildId(),
            p.documentVersion(),
            p.contentRevision(),
            p.model(),
            p.dimensions(),
            p.indexedChunks(),
            p.chunking(),
            Instant.now());
    var chunks =
        jdbc.query(
            "SELECT * FROM document_embedding_chunk WHERE document_id=? ORDER BY chunk_number LIMIT"
                + " 513",
            (row, n) -> chunk(row),
            document);
    validateChunks(snapshot, chunks);
    // Check every source row, not only aggregate MIN metadata from the status endpoint.
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_embedding_chunk WHERE document_id=? AND"
                + " (content_revision<>? OR build_id IS NULL OR build_id<>?)",
            Integer.class,
            document,
            p.contentRevision(),
            p.buildId())
        != 0) throw ApiException.conflict();
    jdbc.update(
        "INSERT INTO"
            + " embedding_index_snapshot(id,document_id,source_build_id,document_version,content_revision,model,dimensions,chunk_count,chunk_algorithm,chunk_max_code_points,chunk_min_boundary_code_points,integrity_sha256)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
        snapshot.id(),
        document,
        snapshot.sourceBuildId(),
        snapshot.documentVersion(),
        snapshot.contentRevision(),
        snapshot.model(),
        snapshot.dimensions(),
        snapshot.indexedChunks(),
        snapshot.chunking().algorithm(),
        snapshot.chunking().maxCodePoints(),
        snapshot.chunking().minimumBoundaryCodePoints(),
        digest(snapshot, chunks));
    for (var chunk : chunks)
      jdbc.update(
          "INSERT INTO"
              + " embedding_snapshot_chunk(document_id,snapshot_id,chunk_number,segment_index,start_offset,end_offset,embedding)"
              + " VALUES (?,?,?,?,?,?,?)",
          document,
          snapshot.id(),
          chunk.number(),
          chunk.segment(),
          chunk.start(),
          chunk.end(),
          chunk.vector());
    audit.record(actor, "DOCUMENT_EMBEDDING_SNAPSHOT_CREATED", "DOCUMENT", document);
    return find(document, snapshot.id()).metadata();
  }

  public Preview preview(
      String actor, long document, String id, HybridAnswerRetrieval.IndexChange expected) {
    var current = retrieval.documentIndex(actor, document);
    requireExpected(current, expected);
    return inspect(document, find(document, id), current, true);
  }

  // The caller holds the library lock and checks capacity for the final combined result.
  Preview previewWithinLibrary(
      long document, String id, HybridAnswerRetrieval.DocumentIndex current) {
    return inspect(document, find(document, id), current, false);
  }

  public void delete(
      String actor, long document, String id, HybridAnswerRetrieval.IndexChange expected) {
    var current = retrieval.documentIndex(actor, document);
    writable(document);
    requireExpected(current, expected);
    find(document, id);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_library_snapshot_member WHERE snapshot_id=?",
            Integer.class,
            id)
        != 0) throw new ApiException(409, "此快照由整库快照引用，请先移除整库快照");
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_retention_hold WHERE document_id=? AND active=TRUE",
            Integer.class,
            document)
        != 0) throw new ApiException(409, "资料处于保留冻结状态，不能删除索引快照");
    jdbc.update(
        "DELETE FROM embedding_snapshot_chunk WHERE document_id=? AND snapshot_id=?", document, id);
    jdbc.update("DELETE FROM embedding_index_snapshot WHERE document_id=? AND id=?", document, id);
    audit.record(actor, "DOCUMENT_EMBEDDING_SNAPSHOT_DELETED", "DOCUMENT", document);
    audit.record(actor, "EMBEDDING_SNAPSHOT_DELETE_SOURCE", "EMBEDDING_SNAPSHOT", id);
  }

  public HybridAnswerRetrieval.Indexed restore(
      String actor,
      long document,
      String id,
      HybridAnswerRetrieval.IndexChange expected,
      String token) {
    var current = retrieval.documentIndex(actor, document);
    writable(document);
    requireExpected(current, expected);
    var stored = find(document, id);
    var preview = inspect(document, stored, current, true);
    if (!preview.canRestore()) throw new ApiException(409, String.join("；", preview.blockers()));
    if (token == null
        || !MessageDigest.isEqual(
            token.getBytes(StandardCharsets.UTF_8),
            preview.token().getBytes(StandardCharsets.UTF_8)))
      throw new ApiException(409, "恢复条件已变化，请重新检查快照");
    var s = stored.metadata();
    var rows = chunks(document, id);
    // Replaces only the current index, never the source file, ACL, content revision or retention
    // hold.
    jdbc.update(
        "UPDATE embedding_job SET"
            + " state='CANCELLED',version=version+1,lease_token=NULL,lease_until=NULL,error_code=NULL,completed_chunks=0"
            + " WHERE document_id=? AND state IN ('QUEUED','RUNNING','RETRY_WAIT','PAUSED')",
        document);
    jdbc.update("DELETE FROM embedding_job_stage WHERE document_id=?", document);
    jdbc.update("DELETE FROM document_embedding_chunk WHERE document_id=?", document);
    String build = UUID.randomUUID().toString();
    for (var c : rows)
      jdbc.update(
          "INSERT INTO"
              + " document_embedding_chunk(document_id,chunk_number,content_revision,segment_index,start_offset,end_offset,embedding,build_id)"
              + " VALUES (?,?,?,?,?,?,?,?)",
          document,
          c.number(),
          s.contentRevision(),
          c.segment(),
          c.start(),
          c.end(),
          c.vector(),
          build);
    jdbc.update(
        "INSERT INTO"
            + " embedding_index_publication(document_id,build_id,document_version,content_revision,model,dimensions,chunk_count,chunk_algorithm,chunk_max_code_points,chunk_min_boundary_code_points)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?)",
        document,
        build,
        current.documentVersion(),
        s.contentRevision(),
        s.model(),
        s.dimensions(),
        s.indexedChunks(),
        s.chunking().algorithm(),
        s.chunking().maxCodePoints(),
        s.chunking().minimumBoundaryCodePoints());
    audit.record(actor, "DOCUMENT_EMBEDDING_SNAPSHOT_RESTORED", "DOCUMENT", document);
    audit.record(actor, "EMBEDDING_SNAPSHOT_RESTORE_SOURCE", "EMBEDDING_SNAPSHOT", id);
    return new HybridAnswerRetrieval.Indexed(document, s.contentRevision(), s.indexedChunks());
  }

  private Preview inspect(
      long document,
      Stored stored,
      HybridAnswerRetrieval.DocumentIndex current,
      boolean checkCapacity) {
    var s = stored.metadata();
    var reasons = new ArrayList<String>();
    if (!"ACTIVE"
        .equals(
            jdbc.queryForObject(
                "SELECT state FROM knowledge_library WHERE id=(SELECT library_id FROM"
                    + " knowledge_document WHERE id=?)",
                String.class,
                document))) reasons.add("知识库当前为只读状态");
    if (!current.eligible()) reasons.add("资料当前不满足有效发布与索引条件");
    if (s.contentRevision() != current.contentRevision()) reasons.add("快照正文版本与当前资料不一致，请重建索引");
    if (!SiliconFlowEmbedding.MODEL.equals(s.model())
        || s.dimensions() != SiliconFlowEmbedding.DIMENSIONS) reasons.add("快照模型或维度与当前检索模型不兼容");
    var rows = chunks(document, s.id());
    try {
      validateChunks(s, rows);
      if (!stored.digest().equals(digest(s, rows))) reasons.add("快照完整性校验失败");
    } catch (ApiException invalid) {
      reasons.add("快照片段不完整或向量无效");
    }
    if (checkCapacity) {
      int other =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM document_embedding_chunk e JOIN knowledge_document d ON"
                  + " d.id=e.document_id WHERE d.library_id=(SELECT library_id FROM"
                  + " knowledge_document WHERE id=?) AND d.id<>?",
              Integer.class,
              document,
              document);
      if (other + s.indexedChunks() > 1024) reasons.add("恢复后将超过知识库1024段索引上限");
    }
    String token =
        sha(
            (s.id()
                    + ":"
                    + stored.digest()
                    + ":"
                    + current.documentVersion()
                    + ":"
                    + current.buildId()
                    + ":"
                    + locator.partitionPolicy())
                .getBytes(StandardCharsets.UTF_8));
    return new Preview(
        s,
        reasons.isEmpty(),
        List.copyOf(reasons),
        Objects.equals(s.chunking(), locator.partitionPolicy()),
        current.documentVersion(),
        current.buildId(),
        token);
  }

  private void writable(long document) {
    content.requireWritable(content.metadata(document).libraryId());
  }

  private void requireExpected(
      HybridAnswerRetrieval.DocumentIndex current, HybridAnswerRetrieval.IndexChange expected) {
    if (expected == null
        || current.documentVersion() != expected.documentVersion()
        || !Objects.equals(current.buildId(), expected.buildId())) throw ApiException.conflict();
  }

  private Stored find(long document, String id) {
    var rows =
        jdbc.query(
            "SELECT * FROM embedding_index_snapshot WHERE document_id=? AND id=?",
            (row, n) -> stored(row),
            document,
            id);
    if (rows.isEmpty()) throw ApiException.hidden();
    return rows.getFirst();
  }

  private Stored stored(java.sql.ResultSet row) throws java.sql.SQLException {
    return new Stored(
        new Snapshot(
            row.getString("id"),
            row.getString("source_build_id"),
            row.getLong("document_version"),
            row.getLong("content_revision"),
            row.getString("model"),
            row.getInt("dimensions"),
            row.getInt("chunk_count"),
            new CitationLocator.PartitionPolicy(
                row.getString("chunk_algorithm"),
                row.getInt("chunk_max_code_points"),
                row.getInt("chunk_min_boundary_code_points")),
            row.getTimestamp("created_at").toInstant()),
        row.getString("integrity_sha256"));
  }

  private List<Chunk> chunks(long document, String id) {
    return jdbc.query(
        "SELECT * FROM embedding_snapshot_chunk WHERE document_id=? AND snapshot_id=? ORDER BY"
            + " chunk_number LIMIT 513",
        (row, n) -> chunk(row),
        document,
        id);
  }

  private Chunk chunk(java.sql.ResultSet row) throws java.sql.SQLException {
    return new Chunk(
        row.getInt("chunk_number"),
        row.getInt("segment_index"),
        row.getInt("start_offset"),
        row.getInt("end_offset"),
        row.getBytes("embedding"));
  }

  private void validateChunks(Snapshot s, List<Chunk> rows) {
    if (s.dimensions() != SiliconFlowEmbedding.DIMENSIONS
        || rows.isEmpty()
        || rows.size() > 512
        || rows.size() != s.indexedChunks()) throw ApiException.conflict();
    var vectors = new ArrayList<float[]>();
    for (int i = 0; i < rows.size(); i++) {
      var c = rows.get(i);
      if (c.number() != i
          || c.segment() < -1
          || c.start() < 0
          || c.end() <= c.start()
          || c.vector().length != s.dimensions() * 4) throw ApiException.conflict();
      var buffer = ByteBuffer.wrap(c.vector());
      var vector = new float[s.dimensions()];
      for (int j = 0; j < vector.length; j++) vector[j] = buffer.getFloat();
      vectors.add(vector);
    }
    HybridAnswerRetrieval.validateVectors(vectors, rows.size());
  }

  private String digest(Snapshot s, List<Chunk> rows) {
    try {
      var hash = MessageDigest.getInstance("SHA-256");
      for (String field :
          List.of(
              s.id(),
              s.sourceBuildId(),
              "" + s.documentVersion(),
              "" + s.contentRevision(),
              s.model(),
              "" + s.dimensions(),
              "" + s.indexedChunks(),
              s.chunking().algorithm(),
              "" + s.chunking().maxCodePoints(),
              "" + s.chunking().minimumBoundaryCodePoints())) {
        byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
        hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        hash.update(bytes);
      }
      for (var c : rows) {
        hash.update(
            ByteBuffer.allocate(16)
                .putInt(c.number())
                .putInt(c.segment())
                .putInt(c.start())
                .putInt(c.end())
                .array());
        hash.update(c.vector());
      }
      return HexFormat.of().formatHex(hash.digest());
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static String sha(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
