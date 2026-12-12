package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.search.SearchIndexRepository;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DocumentMetadataService {
  public record Metadata(
      long documentId,
      String title,
      String source,
      String attribution,
      Instant effectiveFrom,
      Instant expiresAt,
      Long replacementDocumentId,
      String replacementTitle,
      boolean replacementRestricted,
      Instant updatedAt,
      long version,
      String validityState,
      boolean canEdit,
      boolean canManageValidity,
      boolean canViewHistory,
      String securityLevel) {}

  private record Stored(
      String source,
      String attribution,
      Instant effectiveFrom,
      Instant expiresAt,
      Long replacement,
      Instant updatedAt,
      String securityLevel) {}

  private static final Instant MIN_DATE = Instant.parse("1000-01-01T00:00:00Z");
  private static final Instant MAX_DATE = Instant.parse("9999-12-31T23:59:59.999999Z");
  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;
  private final SearchIndexRepository index;
  private final Clock clock;
  private final DocumentMetadataHistoryService history;
  private final DocumentEditLeaseService editLeases;

  public DocumentMetadataService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      AuditService audit,
      SearchIndexRepository index,
      Clock clock,
      DocumentMetadataHistoryService history,
      DocumentEditLeaseService editLeases) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
    this.index = index;
    this.clock = clock;
    this.history = history;
    this.editLeases = editLeases;
  }

  private long user(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    return account.id();
  }

  private ContentRepository.Document readableLocked(String actor, long document) {
    user(actor);
    var initial = content.metadata(document);
    content.lock(initial.libraryId());
    content.requireReadable(document, user(actor));
    return content.metadata(document);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Metadata read(String actor, long document) {
    var target = readableLocked(actor, document);
    long user = user(actor);
    String role = content.role(target.libraryId(), user);
    boolean writable =
        "ACTIVE"
            .equals(
                jdbc.queryForObject(
                    "SELECT state FROM knowledge_library WHERE id=?",
                    String.class,
                    target.libraryId()));
    var stored = stored(document);
    Long replacement = stored.replacement();
    String replacementTitle = null;
    boolean restricted = false;
    if (replacement != null) {
      try {
        content.requireReadable(replacement, user(actor));
        replacementTitle = content.metadata(replacement).title();
        content.requireReadable(replacement, user(actor));
      } catch (ApiException unavailable) {
        if (unavailable.status != 404 && unavailable.status != 403) throw unavailable;
        replacement = null;
        restricted = true;
      }
    }
    Instant asOf = now();
    String validity = temporalState(stored.effectiveFrom(), stored.expiresAt(), asOf);
    if (validity.equals("ACTIVE")) {
      var now = LocalDateTime.ofInstant(asOf, ZoneOffset.UTC);
      boolean superseded =
          jdbc.queryForObject(
              DocumentValiditySql.forDocument()
                  + "SELECT CASE WHEN "
                  + DocumentValiditySql.superseded("d", "?")
                  + " THEN TRUE ELSE FALSE END FROM knowledge_document d WHERE d.id=?",
              Boolean.class,
              document,
              now,
              now,
              document);
      if (superseded) validity = "SUPERSEDED";
    }
    content.requireReadable(document, user(actor));
    return new Metadata(
        document,
        target.title(),
        stored.source(),
        stored.attribution(),
        stored.effectiveFrom(),
        stored.expiresAt(),
        replacement,
        replacementTitle,
        restricted,
        stored.updatedAt(),
        target.version(),
        validity,
        writable && content.has(target.libraryId(), user, "EDIT"),
        writable && content.canManage(target.libraryId(), user),
        content.canManage(target.libraryId(), user),
        stored.securityLevel());
  }

  public static String temporalState(Instant from, Instant until, Instant asOf) {
    if (from != null && asOf.isBefore(from)) return "NOT_YET_EFFECTIVE";
    if (until != null && !asOf.isBefore(until)) return "EXPIRED";
    return "ACTIVE";
  }

  private Stored stored(long document) {
    return jdbc.queryForObject(
        """
        SELECT COALESCE(m.source,'') AS source,COALESCE(m.attribution,'') AS attribution,
               m.effective_from,m.expires_at,m.replacement_document_id,
               COALESCE(m.updated_at,d.created_at) AS updated_at,m.security_level
        FROM knowledge_document d LEFT JOIN document_metadata m ON m.document_id=d.id WHERE d.id=?
        """,
        (row, position) -> {
          LocalDateTime from = row.getObject("effective_from", LocalDateTime.class);
          LocalDateTime until = row.getObject("expires_at", LocalDateTime.class);
          return new Stored(
              row.getString("source"),
              row.getString("attribution"),
              from == null ? null : from.toInstant(ZoneOffset.UTC),
              until == null ? null : until.toInstant(ZoneOffset.UTC),
              row.getObject("replacement_document_id", Long.class),
              row.getTimestamp("updated_at").toInstant(),
              row.getString("security_level"));
        },
        document);
  }

  private ContentRepository.Document writable(String actor, long document, boolean ownerOnly) {
    var target = readableLocked(actor, document);
    String role = content.role(target.libraryId(), user(actor));
    if (ownerOnly
        ? !content.canManage(target.libraryId(), user(actor))
        : !content.has(target.libraryId(), user(actor), "EDIT")) throw ApiException.forbidden();
    content.requireWritable(target.libraryId());
    return target;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void saveMetadata(
      String actor, long document, String title, String source, String attribution, long version) {
    saveMetadata(actor, document, title, source, attribution, version, null);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void saveMetadata(
      String actor,
      long document,
      String title,
      String source,
      String attribution,
      long version,
      DocumentEditLeaseService.Proof proof) {
    saveMetadata(actor, document, title, source, attribution, version, null, false, proof);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void saveMetadataV2(
      String actor,
      long document,
      String title,
      String source,
      String attribution,
      long version,
      String securityLevel) {
    saveMetadataV2(actor, document, title, source, attribution, version, securityLevel, null);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void saveMetadataV2(
      String actor,
      long document,
      String title,
      String source,
      String attribution,
      long version,
      String securityLevel,
      DocumentEditLeaseService.Proof proof) {
    saveMetadata(actor, document, title, source, attribution, version, securityLevel, true, proof);
  }

  private void saveMetadata(
      String actor,
      long document,
      String title,
      String source,
      String attribution,
      long version,
      String securityLevel,
      boolean changeSecurity,
      DocumentEditLeaseService.Proof proof) {
    var target = writable(actor, document, false);
    // Drafts and pending imports have no lease. Never downgrade a submitted proof to a legacy
    // write.
    if (proof != null
        || ("PUBLISHED".equals(target.status()) && "READY".equals(target.parseState())))
      editLeases.checkWrite(actor, document, proof);
    if (changeSecurity
        && (securityLevel == null
            || !java.util.Set.of("INTERNAL", "SENSITIVE", "CONFIDENTIAL").contains(securityLevel)))
      throw new ApiException(400, "资料密级必填，请选择内部、敏感或机密");
    String normalizedTitle = field(title, 200, "标题", true);
    String normalizedSource = field(source, 512, "来源", false);
    String normalizedAttribution = field(attribution, 120, "作者署名", false);
    var before = history.capture(document);
    bump(document, version, normalizedTitle);
    history.ensureInitial(document, before);
    ensure(document);
    jdbc.update(
        "UPDATE document_metadata SET source=?,attribution=?,updated_at=?,"
            + "security_level=CASE WHEN ? THEN ? ELSE security_level END WHERE document_id=?",
        normalizedSource,
        normalizedAttribution,
        Timestamp.from(now()),
        changeSecurity,
        securityLevel,
        document);
    index.rebuild(document);
    history.record(actor, document, "METADATA_SAVED", before);
    if (proof != null) editLeases.checkWrite(actor, document, proof);
    audit.record(actor, "DOCUMENT_METADATA_SAVED", "DOCUMENT", document);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void saveValidity(
      String actor,
      long document,
      Instant effectiveFrom,
      Instant expiresAt,
      Long replacement,
      long version) {
    var target = writable(actor, document, true);
    effectiveFrom = micros(effectiveFrom);
    expiresAt = micros(expiresAt);
    date(effectiveFrom);
    date(expiresAt);
    if (effectiveFrom != null && expiresAt != null && !effectiveFrom.isBefore(expiresAt))
      throw new ApiException(400, "到期时间必须晚于生效时间");
    if (replacement != null) {
      if (replacement <= 0 || replacement == document) throw new ApiException(400, "替代资料不能是当前资料");
      content.requireReadable(replacement, user(actor));
      var successor = content.metadata(replacement);
      if (successor.libraryId() != target.libraryId()
          || !successor.status().equals("PUBLISHED")
          || !successor.parseState().equals("READY")
          || successor.deletedAt() != null) throw new ApiException(400, "请选择本知识库内已发布且可访问的替代资料");
    }
    validateGraph(target.libraryId(), document, replacement);
    var before = history.capture(document);
    bump(document, version, null);
    history.ensureInitial(document, before);
    ensure(document);
    jdbc.update(
        "UPDATE document_metadata SET"
            + " effective_from=?,expires_at=?,replacement_document_id=?,updated_at=? WHERE"
            + " document_id=?",
        utc(effectiveFrom),
        utc(expiresAt),
        replacement,
        Timestamp.from(now()),
        document);
    history.record(actor, document, "VALIDITY_SAVED", before);
    audit.record(actor, "DOCUMENT_VALIDITY_SAVED", "DOCUMENT", document);
  }

  private void validateGraph(long library, long document, Long replacement) {
    Map<Long, Long> successors = new HashMap<>();
    jdbc.query(
        "SELECT m.document_id,m.replacement_document_id FROM document_metadata m JOIN"
            + " knowledge_document d ON d.id=m.document_id WHERE d.library_id=? AND"
            + " m.replacement_document_id IS NOT NULL",
        row -> {
          successors.put(row.getLong(1), row.getLong(2));
        },
        library);
    if (replacement == null) successors.remove(document);
    else successors.put(document, replacement);
    for (long root : successors.keySet()) {
      var visited = new HashSet<Long>();
      long cursor = root;
      int depth = 0;
      while (successors.containsKey(cursor)) {
        if (!visited.add(cursor)) throw new ApiException(400, "替代关系不能形成循环");
        if (++depth > DocumentValiditySql.MAX_REPLACEMENT_DEPTH)
          throw new ApiException(400, "替代关系链最多64层");
        cursor = successors.get(cursor);
      }
    }
  }

  private void bump(long document, long version, String title) {
    if (version < 0) throw new ApiException(400, "版本号无效");
    if (jdbc.update(
            "UPDATE knowledge_document SET title=COALESCE(?,title),version=version+1 WHERE id=? AND"
                + " version=? AND deleted_at IS NULL",
            title,
            document,
            version)
        != 1) throw ApiException.conflict();
  }

  private String field(String value, int maximum, String name, boolean required) {
    String normalized = value == null ? "" : value.strip();
    if ((required && normalized.isEmpty())
        || normalized.codePointCount(0, normalized.length()) > maximum)
      throw new ApiException(400, name + "需" + (required ? "1" : "0") + "至" + maximum + "字符");
    return normalized;
  }

  private void date(Instant value) {
    if (value != null && (value.isBefore(MIN_DATE) || value.isAfter(MAX_DATE)))
      throw new ApiException(400, "有效期时间需在1000年至9999年之间");
  }

  private LocalDateTime utc(Instant value) {
    return value == null ? null : LocalDateTime.ofInstant(value, ZoneOffset.UTC);
  }

  private Instant micros(Instant value) {
    return value == null ? null : value.truncatedTo(ChronoUnit.MICROS);
  }

  private Instant now() {
    return micros(clock.instant());
  }

  private void ensure(long document) {
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_metadata WHERE document_id=?", Long.class, document)
        == 0)
      jdbc.update(
          "INSERT INTO document_metadata(document_id,updated_at) SELECT id,created_at FROM"
              + " knowledge_document WHERE id=?",
          document);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void touch(long document) {
    ensure(document);
    jdbc.update(
        "UPDATE document_metadata SET updated_at=? WHERE document_id=?",
        Timestamp.from(now()),
        document);
  }
}
