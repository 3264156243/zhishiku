package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class LibraryAccessRequestService {
  public record Entry(boolean enabled, long version, Instant expiresAt) {}

  public record Issued(boolean enabled, long version, Instant expiresAt, String code) {
    @Override
    public String toString() {
      return "LibraryAccessEntry[redacted]";
    }
  }

  public record Target(
      long libraryId, String libraryName, List<String> permissions, int maxDurationDays) {}

  public record Request(
      long id,
      long libraryId,
      String libraryName,
      long applicantId,
      String applicantName,
      List<String> requestedPermissions,
      int durationDays,
      String reason,
      String state,
      long version,
      List<String> grantedPermissions,
      Instant approvedAt,
      Instant expiresAt,
      String comment,
      String reviewerName,
      String revocationComment,
      Instant serverTime) {}

  public record Page(List<Request> items, Long nextBefore) {}

  private record Code(long library, String name, long version) {}

  private record Pending(
      long library, long applicant, int duration, boolean edit, boolean download) {}

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final ContentRepository content;
  private final AuditService audit;
  private final SecureRandom random = new SecureRandom();

  public LibraryAccessRequestService(
      JdbcTemplate jdbc, AccountService accounts, ContentRepository content, AuditService audit) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.content = content;
    this.audit = audit;
  }

  private Instant now() {
    return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class).toInstant();
  }

  private AccountService.Account user(String actor) {
    var user = accounts.require(actor);
    if (user.mustChangePassword()) throw ApiException.forbidden();
    return user;
  }

  private void manager(String actor, long library) {
    long id = user(actor).id();
    if (!content.canManage(library, id)) throw ApiException.hidden();
    content.requireManage(library, id);
  }

  private void lockUser(long id) {
    if (jdbc.query("SELECT id FROM app_user WHERE id=? FOR UPDATE", (r, i) -> r.getLong(1), id)
        .isEmpty()) throw ApiException.hidden();
  }

  private static String text(String value, String field) {
    if (value == null || value.isBlank() || value.length() > 500 || value.indexOf('\0') >= 0)
      throw new ApiException(400, field + "需1至500字符");
    return value.strip();
  }

  private static List<String> rights(List<String> rights) {
    if (rights == null
        || rights.isEmpty()
        || rights.size() > 3
        || rights.stream().anyMatch(Objects::isNull)
        || new HashSet<>(rights).size() != rights.size()
        || !rights.contains("READ")
        || !Set.of("READ", "EDIT", "DOWNLOAD").containsAll(rights))
      throw new ApiException(400, "申请权限只能为阅读、编辑和下载，阅读为必选项");
    return rights;
  }

  private static void days(int value) {
    if (value < 1 || value > 30) throw new ApiException(400, "申请期限需为1至30天");
  }

  private static String digest(String code) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(code.getBytes(StandardCharsets.US_ASCII)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static void code(String code) {
    if (code == null || !code.matches("[A-Za-z0-9_-]{43}")) throw new ApiException(400, "申请码格式无效");
  }

  private Code resolveCode(String code) {
    code(code);
    var rows =
        jdbc.query(
            "SELECT e.library_id,l.name,e.version FROM library_access_entry e JOIN"
                + " knowledge_library l ON l.id=e.library_id WHERE e.code_hash=? AND e.enabled=TRUE"
                + " AND e.expires_at>CURRENT_TIMESTAMP(6) AND l.state='ACTIVE'",
            (r, i) -> new Code(r.getLong(1), r.getString(2), r.getLong(3)),
            digest(code));
    if (rows.isEmpty()) throw ApiException.hidden();
    return rows.getFirst();
  }

  public Entry entry(String actor, long library) {
    content.lock(library);
    manager(actor, library);
    return entryState(library);
  }

  private Entry entryState(long library) {
    var time = now();
    var rows =
        jdbc.query(
            "SELECT enabled,version,expires_at FROM library_access_entry WHERE library_id=?",
            (r, i) ->
                new Entry(
                    r.getBoolean(1) && r.getTimestamp(3).toInstant().isAfter(time),
                    r.getLong(2),
                    r.getTimestamp(3).toInstant()),
            library);
    return rows.isEmpty() ? new Entry(false, 0, null) : rows.getFirst();
  }

  public Issued rotate(String actor, long library, long version) {
    content.lock(library);
    manager(actor, library);
    content.requireWritable(library);
    content.requireShareableLibrary(library);
    if (version < 0 || version == Long.MAX_VALUE) throw ApiException.conflict();
    var state = entryState(library);
    if (state.version() != version) throw ApiException.conflict();
    byte[] bytes = new byte[32];
    random.nextBytes(bytes);
    String code = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    Instant expires = now().plus(30, ChronoUnit.DAYS);
    if (state.expiresAt() == null)
      jdbc.update(
          "INSERT INTO library_access_entry(library_id,code_hash,enabled,version,expires_at) VALUES"
              + " (?,?,TRUE,1,?)",
          library,
          digest(code),
          Timestamp.from(expires));
    else if (jdbc.update(
            "UPDATE library_access_entry SET"
                + " code_hash=?,enabled=TRUE,version=version+1,expires_at=? WHERE library_id=? AND"
                + " version=?",
            digest(code),
            Timestamp.from(expires),
            library,
            version)
        != 1) throw ApiException.conflict();
    audit.record(actor, "ACCESS_ENTRY_ROTATED", "LIBRARY", library);
    return new Issued(true, version + 1, expires, code);
  }

  public Entry disable(String actor, long library, long version) {
    content.lock(library);
    manager(actor, library);
    if (jdbc.update(
            "UPDATE library_access_entry SET enabled=FALSE,version=version+1 WHERE library_id=? AND"
                + " version=?",
            library,
            version)
        != 1) throw ApiException.conflict();
    audit.record(actor, "ACCESS_ENTRY_DISABLED", "LIBRARY", library);
    return entryState(library);
  }

  public Target resolve(String actor, String code) {
    user(actor);
    var target = resolveCode(code);
    content.lock(target.library());
    target = resolveCode(code);
    user(actor);
    return new Target(target.library(), target.name(), List.of("READ", "EDIT", "DOWNLOAD"), 30);
  }

  public Request submit(
      String actor, String code, List<String> requested, int duration, String reason) {
    rights(requested);
    days(duration);
    reason = text(reason, "申请理由");
    var account = user(actor);
    var target = resolveCode(code);
    content.lock(target.library());
    target = resolveCode(code);
    lockUser(account.id());
    account = user(actor);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM library_access_request WHERE applicant_id=? AND state='PENDING'",
            Long.class,
            account.id())
        >= 20) throw new ApiException(409, "每个账号最多保留20条待处理申请");
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM library_access_request WHERE library_id=? AND applicant_id=? AND"
                + " state='PENDING'",
            Long.class,
            target.library(),
            account.id())
        > 0) throw new ApiException(409, "本知识库已有待处理申请");
    long library = target.library(), user = account.id(), entryVersion = target.version();
    String name = target.name(), why = reason;
    var key = new GeneratedKeyHolder();
    jdbc.update(
        c -> {
          var s =
              c.prepareStatement(
                  "INSERT INTO"
                      + " library_access_request(library_id,library_name,applicant_id,entry_version,requested_edit,requested_download,duration_days,reason,pending_slot,created_at)"
                      + " VALUES (?,?,?,?,?,?,?,?,?,?)",
                  new String[] {"id"});
          s.setLong(1, library);
          s.setString(2, name);
          s.setLong(3, user);
          s.setLong(4, entryVersion);
          s.setBoolean(5, requested.contains("EDIT"));
          s.setBoolean(6, requested.contains("DOWNLOAD"));
          s.setInt(7, duration);
          s.setString(8, why);
          s.setLong(9, user);
          s.setTimestamp(10, Timestamp.from(now()));
          return s;
        },
        key);
    long id = key.getKey().longValue();
    audit.record(actor, "ACCESS_REQUEST_SUBMITTED", "ACCESS_REQUEST", id);
    return own(actor, id);
  }

  private Pending pending(long id) {
    var rows =
        jdbc.query(
            "SELECT library_id,applicant_id,duration_days,requested_edit,requested_download FROM"
                + " library_access_request WHERE id=?",
            (r, i) ->
                new Pending(
                    r.getLong(1), r.getLong(2), r.getInt(3), r.getBoolean(4), r.getBoolean(5)),
            id);
    if (rows.isEmpty()) throw ApiException.hidden();
    return rows.getFirst();
  }

  private Pending lock(String actor, long id, boolean owner) {
    var row = pending(id);
    content.lock(row.library());
    row = pending(id);
    if (owner) {
      if (user(actor).id() != row.applicant()) throw ApiException.hidden();
    } else manager(actor, row.library());
    lockUser(row.applicant());
    user(actor);
    return row;
  }

  public Request approve(
      String actor, long id, long version, List<String> granted, int duration, String comment) {
    rights(granted);
    days(duration);
    comment = text(comment, "审批意见");
    var row = lock(actor, id, false);
    content.requireWritable(row.library());
    long reviewer = user(actor).id();
    if (reviewer == row.applicant()) throw ApiException.forbidden();
    if (duration > row.duration()
        || (granted.contains("EDIT") && !row.edit())
        || (granted.contains("DOWNLOAD") && !row.download()))
      throw new ApiException(400, "只能批准请求范围内的权限和期限");
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM app_user WHERE id=? AND enabled=TRUE AND"
                + " must_change_password=FALSE",
            Long.class,
            row.applicant())
        != 1) throw new ApiException(409, "申请账号当前不可用");
    Instant time = now();
    if (jdbc.update(
            "UPDATE library_access_request SET"
                + " state='APPROVED',pending_slot=NULL,reviewer_id=?,review_comment=?,granted_edit=?,granted_download=?,approved_at=?,expires_at=?,version=version+1"
                + " WHERE id=? AND version=? AND state='PENDING'",
            reviewer,
            comment,
            granted.contains("EDIT"),
            granted.contains("DOWNLOAD"),
            Timestamp.from(time),
            Timestamp.from(time.plus(duration, ChronoUnit.DAYS)),
            id,
            version)
        != 1) throw ApiException.conflict();
    audit.record(actor, "ACCESS_REQUEST_APPROVED", "ACCESS_REQUEST", id);
    return read(id);
  }

  public Request reject(String actor, long id, long version, String comment) {
    comment = text(comment, "审批意见");
    var row = lock(actor, id, false);
    if (user(actor).id() == row.applicant()) throw ApiException.forbidden();
    if (jdbc.update(
            "UPDATE library_access_request SET"
                + " state='REJECTED',pending_slot=NULL,reviewer_id=?,review_comment=?,version=version+1"
                + " WHERE id=? AND version=? AND state='PENDING'",
            user(actor).id(),
            comment,
            id,
            version)
        != 1) throw ApiException.conflict();
    audit.record(actor, "ACCESS_REQUEST_REJECTED", "ACCESS_REQUEST", id);
    return read(id);
  }

  public Request withdraw(String actor, long id, long version) {
    lock(actor, id, true);
    if (jdbc.update(
            "UPDATE library_access_request SET"
                + " state='WITHDRAWN',pending_slot=NULL,version=version+1 WHERE id=? AND version=?"
                + " AND state='PENDING'",
            id,
            version)
        != 1) throw ApiException.conflict();
    audit.record(actor, "ACCESS_REQUEST_WITHDRAWN", "ACCESS_REQUEST", id);
    return read(id);
  }

  public Request revoke(String actor, long id, long version, String comment) {
    comment = text(comment, "撤销意见");
    lock(actor, id, false);
    if (jdbc.update(
            "UPDATE library_access_request SET"
                + " state='REVOKED',revoked_by=?,revocation_comment=?,version=version+1 WHERE id=?"
                + " AND version=? AND state='APPROVED' AND expires_at>CURRENT_TIMESTAMP(6)",
            user(actor).id(),
            comment,
            id,
            version)
        != 1) throw ApiException.conflict();
    audit.record(actor, "ACCESS_REQUEST_REVOKED", "ACCESS_REQUEST", id);
    return read(id);
  }

  private static List<String> rights(boolean edit, boolean download) {
    var result = new ArrayList<String>();
    result.add("READ");
    if (edit) result.add("EDIT");
    if (download) result.add("DOWNLOAD");
    return List.copyOf(result);
  }

  private String projection() {
    return "SELECT r.*,u.display_name AS applicant_name,v.display_name AS reviewer_name FROM"
               + " library_access_request r JOIN app_user u ON u.id=r.applicant_id LEFT JOIN"
               + " app_user v ON v.id=r.reviewer_id ";
  }

  private Request map(java.sql.ResultSet r, Instant time) throws java.sql.SQLException {
    Instant expires =
        r.getTimestamp("expires_at") == null ? null : r.getTimestamp("expires_at").toInstant();
    String state = r.getString("state");
    if ("APPROVED".equals(state) && (expires == null || !time.isBefore(expires))) state = "EXPIRED";
    return new Request(
        r.getLong("id"),
        r.getLong("library_id"),
        r.getString("library_name"),
        r.getLong("applicant_id"),
        r.getString("applicant_name"),
        rights(r.getBoolean("requested_edit"), r.getBoolean("requested_download")),
        r.getInt("duration_days"),
        r.getString("reason"),
        state,
        r.getLong("version"),
        r.getTimestamp("approved_at") == null
            ? List.of()
            : rights(r.getBoolean("granted_edit"), r.getBoolean("granted_download")),
        r.getTimestamp("approved_at") == null ? null : r.getTimestamp("approved_at").toInstant(),
        expires,
        r.getString("review_comment"),
        r.getString("reviewer_name"),
        r.getString("revocation_comment"),
        time);
  }

  private Request read(long id) {
    var time = now();
    return jdbc.query(projection() + "WHERE r.id=?", (r, i) -> map(r, time), id).stream()
        .findFirst()
        .orElseThrow(ApiException::hidden);
  }

  private Request own(String actor, long id) {
    if (pending(id).applicant() != user(actor).id()) throw ApiException.hidden();
    return read(id);
  }

  private Page page(String condition, long before, Object... args) {
    if (before < 1) throw new ApiException(400, "分页游标无效");
    var values = new ArrayList<Object>(Arrays.asList(args));
    values.add(before);
    var time = now();
    var rows =
        jdbc.query(
            projection() + "WHERE " + condition + " AND r.id<? ORDER BY r.id DESC LIMIT 21",
            (r, i) -> map(r, time),
            values.toArray());
    var visible = rows.stream().limit(20).toList();
    return new Page(visible, rows.size() > 20 ? visible.getLast().id() : null);
  }

  public Page mine(String actor, long before) {
    var user = user(actor);
    var result = page("r.applicant_id=?", before, user.id());
    user(actor);
    return result;
  }

  public Page list(String actor, long library, String state, long before) {
    content.lock(library);
    manager(actor, library);
    if (!List.of("PENDING", "ALL").contains(state)) throw new ApiException(400, "申请筛选无效");
    return page(
        "r.library_id=?" + (state.equals("PENDING") ? " AND r.state='PENDING'" : ""),
        before,
        library);
  }

  public Page incoming(String actor, long before) {
    var actorAccount = user(actor);
    var result =
        page(
            "r.state='PENDING' AND r.applicant_id<>? AND EXISTS (SELECT 1 FROM knowledge_library"
                + " incoming_library WHERE incoming_library.id=r.library_id AND"
                + " incoming_library.state='ACTIVE') AND EXISTS (SELECT 1 FROM app_user"
                + " incoming_user WHERE incoming_user.id=? AND incoming_user.enabled=TRUE AND"
                + " incoming_user.must_change_password=FALSE AND (incoming_user.system_role='ADMIN'"
                + " OR EXISTS (SELECT 1 FROM library_member incoming_member WHERE"
                + " incoming_member.library_id=r.library_id AND"
                + " incoming_member.user_id=incoming_user.id AND"
                + " (incoming_member.member_role='OWNER' OR"
                + " COALESCE(incoming_member.can_manage,FALSE)))))",
            before,
            actorAccount.id(),
            actorAccount.id());
    user(actor);
    return result;
  }
}
