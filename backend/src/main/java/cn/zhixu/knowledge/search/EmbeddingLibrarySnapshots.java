package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.conversation.CitationLocator;
import cn.zhixu.knowledge.identity.AccountService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** A manifest of existing immutable document snapshots, protected by the library write lock. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class EmbeddingLibrarySnapshots {
  private static final int MAX_SNAPSHOTS = 10;
  private static final int MAX_CHUNKS = 1024;
  private static final RowMapper<Header> HEADER =
      (row, index) ->
          new Header(
              new Snapshot(
                  row.getString("id"),
                  row.getInt("document_count"),
                  row.getInt("chunk_count"),
                  row.getTimestamp("created_at").toInstant()),
              row.getString("inventory_sha256"));

  public record Snapshot(String id, int documents, int chunks, Instant createdAt) {}

  public record Entry(Snapshot snapshot, boolean complete) {}

  public record Preview(
      Snapshot snapshot, boolean canRestore, List<String> blockers, String token) {}

  public record Restored(int documents, int chunks) {}

  private record Header(Snapshot snapshot, String inventoryHash) {}

  private record Scope(long library, AccountService.Account operator, boolean writable) {}

  private record Current(
      long document, HybridAnswerRetrieval.DocumentIndex index, boolean participates) {
    HybridAnswerRetrieval.IndexChange expected() {
      return new HybridAnswerRetrieval.IndexChange(index.documentVersion(), index.buildId());
    }
  }

  private record Member(long document, String snapshot, String sourceBuild, int chunks) {}

  private record RestoreItem(
      Current current, Member member, EmbeddingSnapshotService.Preview check) {}

  private record Plan(Preview preview, List<RestoreItem> items) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final EmbeddingMigrationService migrations;
  private final HybridAnswerRetrieval retrieval;
  private final CitationLocator locator;
  private final EmbeddingSnapshotService snapshots;
  private final AuditService audit;
  private final ObjectMapper mapper;

  public EmbeddingLibrarySnapshots(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      EmbeddingMigrationService migrations,
      HybridAnswerRetrieval retrieval,
      CitationLocator locator,
      EmbeddingSnapshotService snapshots,
      AuditService audit,
      ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.migrations = migrations;
    this.retrieval = retrieval;
    this.locator = locator;
    this.snapshots = snapshots;
    this.audit = audit;
    this.mapper = mapper;
  }

  public List<Entry> list(String actor, long library) {
    var scope = scope(actor, library);
    var headers =
        jdbc.query(
            "SELECT * FROM embedding_library_snapshot WHERE library_id=? ORDER BY created_at DESC,"
                + " id DESC LIMIT ?",
            HEADER,
            library,
            MAX_SNAPSHOTS);
    var checked = new HashSet<Long>();
    var entries = new ArrayList<Entry>();
    for (var header : headers) {
      var members = members(scope, header.snapshot().id(), checked);
      entries.add(new Entry(header.snapshot(), complete(header, members)));
    }
    return List.copyOf(entries);
  }

  public Snapshot create(String actor, long library) {
    var scope = scope(actor, library);
    var current = inventory(actor, scope).stream().filter(Current::participates).toList();
    if (!scope.writable()) throw new ApiException(409, "知识库当前只读，不能保存整库快照");
    if (hasPendingJobs(library)) throw new ApiException(409, "请等待知识库索引任务完成后再保存快照");
    if (current.isEmpty()) throw new ApiException(409, "当前没有参与索引的资料");
    if (current.stream()
        .anyMatch(i -> !"READY".equals(i.index().state()) || i.index().publication() == null))
      throw new ApiException(409, "存在尚未发布有效索引的资料，请先完成索引");
    int chunks = current.stream().mapToInt(i -> i.index().indexedChunks()).sum();
    if (chunks > MAX_CHUNKS) throw new ApiException(409, "快照超过整库1024段上限");
    String hash =
        fingerprint(current.stream().map(i -> List.of(i.document(), i.index().buildId())).toList());
    var existing =
        jdbc.query(
            "SELECT * FROM embedding_library_snapshot WHERE library_id=? AND inventory_sha256=?",
            HEADER,
            library,
            hash);
    if (!existing.isEmpty()) {
      var header = existing.getFirst();
      var members = members(scope, header.snapshot().id(), new HashSet<>());
      if (!complete(header, members)) throw ApiException.conflict();
      for (int i = 0; i < current.size(); i++) {
        var item = current.get(i);
        var member = members.get(i);
        requireValidCopy(item, member.snapshot());
      }
      return header.snapshot();
    }
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM embedding_library_snapshot WHERE library_id=?",
            Integer.class,
            library)
        >= MAX_SNAPSHOTS) throw new ApiException(409, "此知识库已有10份整库快照，请先清理旧记录");
    String id = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO embedding_library_snapshot(id,library_id,document_count,chunk_count,"
            + " inventory_sha256) VALUES(?,?,?,?,?)",
        id,
        library,
        current.size(),
        chunks,
        hash);
    for (var item : current) {
      var snapshot = snapshots.create(actor, item.document(), item.expected());
      requireValidCopy(item, snapshot.id());
      jdbc.update(
          "INSERT INTO embedding_library_snapshot_member(library_snapshot_id,snapshot_id)"
              + " VALUES(?,?)",
          id,
          snapshot.id());
    }
    audit.record(actor, "LIBRARY_EMBEDDING_SNAPSHOT_CREATED", "LIBRARY", library);
    audit.record(
        actor, "LIBRARY_EMBEDDING_SNAPSHOT_CREATE_SOURCE", "EMBEDDING_LIBRARY_SNAPSHOT", id);
    return find(library, id).snapshot();
  }

  public Preview preview(String actor, long library, String id) {
    return plan(actor, library, id).preview();
  }

  public Restored restore(String actor, long library, String id, String token) {
    var plan = plan(actor, library, id);
    var check = plan.preview();
    if (!check.canRestore()
        || token == null
        || !MessageDigest.isEqual(
            check.token().getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8)))
      throw new ApiException(409, "整库恢复条件已变化或存在阻断，请重新核对");

    // Shrink first so each existing single-document capacity check can still run.
    var ordered =
        plan.items().stream()
            .sorted(
                Comparator.comparingInt(
                        (RestoreItem i) ->
                            i.member().chunks() - i.current().index().indexedChunks())
                    .thenComparingLong(i -> i.current().document()))
            .toList();
    for (var item : ordered)
      snapshots.restore(
          actor,
          item.current().document(),
          item.member().snapshot(),
          item.current().expected(),
          item.check().token());
    audit.record(actor, "LIBRARY_EMBEDDING_SNAPSHOT_RESTORED", "LIBRARY", library);
    audit.record(
        actor, "LIBRARY_EMBEDDING_SNAPSHOT_RESTORE_SOURCE", "EMBEDDING_LIBRARY_SNAPSHOT", id);
    return new Restored(check.snapshot().documents(), check.snapshot().chunks());
  }

  public void delete(String actor, long library, String id) {
    var scope = scope(actor, library);
    find(library, id);
    members(scope, id, new HashSet<>());
    content.requireWritable(library);
    // Shared document snapshots and their retention holds remain intact.
    jdbc.update("DELETE FROM embedding_library_snapshot WHERE library_id=? AND id=?", library, id);
    audit.record(actor, "LIBRARY_EMBEDDING_SNAPSHOT_DELETED", "LIBRARY", library);
    audit.record(
        actor, "LIBRARY_EMBEDDING_SNAPSHOT_DELETE_SOURCE", "EMBEDDING_LIBRARY_SNAPSHOT", id);
  }

  private Plan plan(String actor, long library, String id) {
    var scope = scope(actor, library);
    var header = find(library, id);
    var saved = header.snapshot();
    var members = members(scope, id, new HashSet<>());
    var current = inventory(actor, scope);
    var eligible = current.stream().filter(Current::participates).toList();
    var blockers = new ArrayList<String>();
    if (!scope.writable()) blockers.add("知识库当前只读");
    if (!complete(header, members)) blockers.add("快照成员已缺失或不完整");
    if (!eligible.stream()
        .map(Current::document)
        .toList()
        .equals(members.stream().map(Member::document).toList())) blockers.add("当前参与检索的资料范围与快照不一致");
    if (hasPendingJobs(library)) blockers.add("请等待未完成的索引任务结束");
    var items = new ArrayList<RestoreItem>();
    if (blockers.isEmpty()) {
      int physical =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM document_embedding_chunk e JOIN knowledge_document d ON"
                  + " d.id=e.document_id WHERE d.library_id=?",
              Integer.class,
              library);
      if (physical
              - eligible.stream().mapToInt(i -> i.index().indexedChunks()).sum()
              + saved.chunks()
          > MAX_CHUNKS) blockers.add("恢复后将超过知识库1024段索引上限");
      for (int i = 0; i < eligible.size(); i++) {
        var item = eligible.get(i);
        var member = members.get(i);
        var check =
            snapshots.previewWithinLibrary(item.document(), member.snapshot(), item.index());
        if (!check.canRestore()) {
          blockers.addAll(check.blockers());
          break;
        }
        items.add(new RestoreItem(item, member, check));
      }
    }
    String token =
        blockers.isEmpty()
            ? fingerprint(
                List.of(
                    id,
                    actor,
                    scope.operator().authVersion(),
                    jdbc.queryForObject(
                        "SELECT version FROM knowledge_library WHERE id=?", Long.class, library),
                    current,
                    items.stream().map(i -> i.check().token()).toList()))
            : null;
    return new Plan(new Preview(saved, blockers.isEmpty(), List.copyOf(blockers), token), items);
  }

  private Scope scope(String actor, long library) {
    var config = migrations.configuration(actor, library);
    return new Scope(library, accounts.require(actor), config.writable());
  }

  private List<Current> inventory(String actor, Scope scope) {
    var ids =
        jdbc.queryForList(
            "SELECT id FROM knowledge_document WHERE library_id=? AND deleted_at IS NULL ORDER BY"
                + " id LIMIT ?",
            Long.class,
            scope.library(),
            EmbeddingMigrationService.MAX_DOCUMENTS + 1);
    for (long id : ids) content.requireReadable(id, scope.operator().id());
    if (ids.size() > EmbeddingMigrationService.MAX_DOCUMENTS)
      throw new ApiException(409, "整库快照及恢复最多核对200份资料");
    return ids.stream()
        .map(
            id -> {
              var index = retrieval.documentIndex(actor, id);
              return new Current(
                  id,
                  index,
                  index.eligible() && !locator.partition(content.document(id), 1).isEmpty());
            })
        .toList();
  }

  private Header find(long library, String id) {
    var rows =
        jdbc.query(
            "SELECT * FROM embedding_library_snapshot WHERE library_id=? AND id=?",
            HEADER,
            library,
            id);
    if (rows.isEmpty()) throw ApiException.hidden();
    return rows.getFirst();
  }

  private List<Member> members(Scope scope, String id, Set<Long> checked) {
    var rows =
        jdbc.query(
            "SELECT s.document_id,s.id,s.source_build_id,s.chunk_count,d.library_id FROM"
                + " embedding_library_snapshot_member m JOIN embedding_index_snapshot s ON"
                + " s.id=m.snapshot_id JOIN knowledge_document d ON d.id=s.document_id WHERE"
                + " m.library_snapshot_id=? ORDER BY s.document_id,s.id",
            (row, index) -> {
              if (row.getLong(5) != scope.library()) throw ApiException.hidden();
              return new Member(row.getLong(1), row.getString(2), row.getString(3), row.getInt(4));
            },
            id);
    for (var member : rows)
      if (checked.add(member.document()))
        content.requireGovernanceRead(member.document(), scope.operator().id());
    return rows;
  }

  private boolean complete(Header header, List<Member> members) {
    var saved = header.snapshot();
    return saved.documents() > 0
        && saved.documents() <= EmbeddingMigrationService.MAX_DOCUMENTS
        && saved.chunks() > 0
        && saved.chunks() <= MAX_CHUNKS
        && members.size() == saved.documents()
        && members.stream().map(Member::document).distinct().count() == saved.documents()
        && members.stream().mapToInt(Member::chunks).sum() == saved.chunks()
        && header
            .inventoryHash()
            .equals(
                fingerprint(
                    members.stream().map(m -> List.of(m.document(), m.sourceBuild())).toList()));
  }

  private void requireValidCopy(Current item, String id) {
    var checked = snapshots.previewWithinLibrary(item.document(), id, item.index());
    if (!checked.canRestore()) throw new ApiException(409, String.join("；", checked.blockers()));
  }

  private boolean hasPendingJobs(long library) {
    return jdbc.queryForObject(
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
            > 0;
  }

  private String fingerprint(Object value) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(value)));
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot fingerprint library snapshot", failure);
    }
  }
}
