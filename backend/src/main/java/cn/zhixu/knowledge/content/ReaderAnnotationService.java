package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class ReaderAnnotationService {
  public record Annotation(
      long id,
      long documentId,
      long contentRevision,
      String quote,
      String positionLabel,
      Integer page,
      String body,
      String color,
      long version,
      Instant createdAt,
      Instant updatedAt,
      boolean historical) {}

  public record Page(List<Annotation> items, Long nextBefore) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final DocumentMetadataService metadata;
  private final AuditService audit;
  private final Clock clock;

  public ReaderAnnotationService(
      JdbcTemplate jdbc,
      ContentRepository content,
      AccountService accounts,
      DocumentMetadataService metadata,
      AuditService audit,
      Clock clock) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.metadata = metadata;
    this.audit = audit;
    this.clock = clock;
  }

  private long user(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.hidden();
    return account.id();
  }

  private ContentRepository.Document readable(String actor, long document) {
    content.requireReadable(document, user(actor));
    var first = content.metadata(document);
    content.lock(first.libraryId());
    content.requireReadable(document, user(actor));
    var target = content.metadata(document);
    if (!"PUBLISHED".equals(target.status())
        || !"READY".equals(target.parseState())
        || !"ACTIVE".equals(metadata.read(actor, document).validityState()))
      throw ApiException.hidden();
    return target;
  }

  private void verify(String actor, long document) {
    readable(actor, document);
  }

  private static void text(String value, int max, boolean required) {
    if (value == null
        || value.length() > max
        || (required && value.isBlank())
        || value.indexOf('\0') >= 0) throw new ApiException(400, "批注内容或位置无效");
  }

  private static void color(String value) {
    if (value == null || !Set.of("YELLOW", "GREEN", "BLUE", "PINK").contains(value))
      throw new ApiException(400, "请选择有效的高亮颜色");
  }

  public Page list(String actor, long document, long before) {
    if (before <= 0) throw new ApiException(400, "分页游标无效");
    var target = readable(actor, document);
    var items =
        jdbc.query(
            "SELECT * FROM reader_annotation WHERE document_id=? AND user_id=? AND id<? ORDER BY id"
                + " DESC LIMIT 21",
            (row, index) -> map(row, target.contentRevision()),
            document,
            user(actor),
            before);
    verify(actor, document);
    var visible = List.copyOf(items.subList(0, Math.min(items.size(), 20)));
    return new Page(visible, items.size() > 20 ? visible.getLast().id() : null);
  }

  public Annotation read(String actor, long document, long id) {
    var target = readable(actor, document);
    var result = find(document, user(actor), id, target.contentRevision());
    verify(actor, document);
    return result;
  }

  private Annotation find(long document, long user, long id, long currentRevision) {
    return jdbc
        .query(
            "SELECT * FROM reader_annotation WHERE id=? AND document_id=? AND user_id=?",
            (row, index) -> map(row, currentRevision),
            id,
            document,
            user)
        .stream()
        .findFirst()
        .orElseThrow(ApiException::hidden);
  }

  public Annotation create(
      String actor,
      long document,
      long revision,
      String quote,
      String position,
      Integer page,
      String body,
      String color) {
    var target = readable(actor, document);
    content.requireWritable(target.libraryId());
    text(quote, 1200, true);
    text(body, 2000, false);
    text(position == null ? "" : position, 160, false);
    color(color);
    if (page != null && (page < 1 || page > 100000)) throw new ApiException(400, "页码须为1至100000");
    if (revision != target.contentRevision()) throw ApiException.conflict();
    long user = user(actor);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM reader_annotation WHERE document_id=? AND user_id=?",
            Long.class,
            document,
            user)
        >= 1000) throw new ApiException(409, "每份资料最多保存1000条个人批注");
    var key = new GeneratedKeyHolder();
    var now = Timestamp.from(Instant.now(clock));
    jdbc.update(
        connection -> {
          var statement =
              connection.prepareStatement(
                  "INSERT INTO"
                      + " reader_annotation(document_id,user_id,content_revision,quote,position_label,page_number,body,color,created_at,updated_at)"
                      + " VALUES (?,?,?,?,?,?,?,?,?,?)",
                  Statement.RETURN_GENERATED_KEYS);
          statement.setLong(1, document);
          statement.setLong(2, user);
          statement.setLong(3, revision);
          statement.setString(4, quote);
          statement.setString(5, position == null ? "" : position.strip());
          statement.setObject(6, page);
          statement.setString(7, body);
          statement.setString(8, color);
          statement.setTimestamp(9, now);
          statement.setTimestamp(10, now);
          return statement;
        },
        key);
    long id = key.getKey().longValue();
    audit.record(actor, "READER_ANNOTATION_CREATED", "DOCUMENT_ANNOTATION", id);
    return read(actor, document, id);
  }

  public Annotation update(
      String actor, long document, long id, long version, String body, String color) {
    var target = readable(actor, document);
    find(document, user(actor), id, target.contentRevision());
    content.requireWritable(target.libraryId());
    text(body, 2000, false);
    color(color);
    if (version < 0) throw new ApiException(400, "版本无效");
    if (jdbc.update(
            "UPDATE reader_annotation SET body=?,color=?,version=version+1,updated_at=? WHERE id=?"
                + " AND document_id=? AND user_id=? AND version=?",
            body,
            color,
            Timestamp.from(Instant.now(clock)),
            id,
            document,
            user(actor),
            version)
        != 1) throw ApiException.conflict();
    audit.record(actor, "READER_ANNOTATION_UPDATED", "DOCUMENT_ANNOTATION", id);
    return read(actor, document, id);
  }

  public void delete(String actor, long document, long id, long version) {
    var target = readable(actor, document);
    find(document, user(actor), id, target.contentRevision());
    content.requireWritable(target.libraryId());
    if (version < 0) throw new ApiException(400, "版本无效");
    if (jdbc.update(
            "DELETE FROM reader_annotation WHERE id=? AND document_id=? AND user_id=? AND"
                + " version=?",
            id,
            document,
            user(actor),
            version)
        != 1) throw ApiException.conflict();
    verify(actor, document);
    audit.record(actor, "READER_ANNOTATION_DELETED", "DOCUMENT_ANNOTATION", id);
  }

  private static Annotation map(java.sql.ResultSet row, long current) throws java.sql.SQLException {
    long revision = row.getLong("content_revision");
    return new Annotation(
        row.getLong("id"),
        row.getLong("document_id"),
        revision,
        row.getString("quote"),
        row.getString("position_label"),
        row.getObject("page_number", Integer.class),
        row.getString("body"),
        row.getString("color"),
        row.getLong("version"),
        row.getTimestamp("created_at").toInstant(),
        row.getTimestamp("updated_at").toInstant(),
        revision != current);
  }
}
