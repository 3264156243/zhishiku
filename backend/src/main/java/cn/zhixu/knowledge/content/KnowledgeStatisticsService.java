package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Management AND current content access. Aggregate outputs contain no employee or query detail. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class KnowledgeStatisticsService {
  public record Library(long id, String name, String state) {}

  public record Directory(List<Library> items, Long nextBefore) {}

  public record Day(LocalDate date, long documents) {}

  public record LibraryAssets(
      long id,
      String name,
      String state,
      long documents,
      long published,
      long pending,
      long drafts,
      long effective,
      long failed,
      long bytes,
      long recent) {}

  public record Assets(
      Instant asOf,
      Instant from,
      String timezone,
      int days,
      int libraries,
      long documents,
      long published,
      long pending,
      long drafts,
      long effective,
      long failed,
      long bytes,
      long recent,
      Map<String, Long> processing,
      Map<String, Long> validity,
      List<Day> trend,
      List<LibraryAssets> items) {}

  public record UsageDay(
      LocalDate date, long searches, long zeroResults, long questions, long citedQuestions) {}

  public record Usage(
      Instant asOf,
      Instant from,
      Instant collectionStartedAt,
      String timezone,
      int days,
      int libraries,
      long searches,
      long zeroResults,
      long questions,
      long citedQuestions,
      long dailyActive,
      long weeklyActive,
      long monthlyActive,
      List<UsageDay> trend) {}

  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final ContentRepository content;

  public KnowledgeStatisticsService(
      JdbcTemplate jdbc, AccountService accounts, ContentRepository content) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.content = content;
  }

  private long user(String actor) {
    var a = accounts.require(actor);
    if (a.mustChangePassword()) throw ApiException.forbidden();
    return a.id();
  }

  private Instant now() {
    return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class).toInstant();
  }

  private static String marks(int n) {
    return String.join(",", Collections.nCopies(n, "?"));
  }

  private static void days(int n) {
    if (!List.of(7, 30, 90).contains(n)) throw new ApiException(400, "统计周期支持7、30或90天");
  }

  private static Instant start(Instant now, int days) {
    return now.atZone(ZONE).toLocalDate().minusDays(days - 1).atStartOfDay(ZONE).toInstant();
  }

  private String librariesSql() {
    return "SELECT l.id,l.name,l.state FROM knowledge_library l JOIN "
        + LibraryMembershipSql.FOR_USER
        + " m ON m.library_id=l.id JOIN app_user statistics_user ON statistics_user.id=m.user_id"
        + " WHERE l.state<>'DELETED' AND (statistics_user.system_role='ADMIN' OR m.can_manage=TRUE)"
        + " ";
  }

  private List<Library> scope(long user, Long library) {
    var args = new ArrayList<Object>(List.of(user, user));
    if (library != null) {
      if (library < 1) throw new ApiException(400, "知识库标识无效");
      args.add(library);
    }
    var result =
        jdbc.query(
            librariesSql() + (library == null ? "" : " AND l.id=?") + " ORDER BY l.id LIMIT 2001",
            (r, n) -> new Library(r.getLong(1), r.getString(2), r.getString(3)),
            args.toArray());
    if (result.size() > 2000) throw new ApiException(422, "统计范围超过2000个知识库，请选择单个知识库");
    if (library != null && result.isEmpty()) throw ApiException.hidden();
    return result;
  }

  private List<Library> lock(String actor, Long library) {
    long id = user(actor);
    var scope = scope(id, library);
    for (var l : scope) content.lock(l.id());
    check(actor, library, scope);
    return scope;
  }

  private void check(String actor, Long library, List<Library> expected) {
    if (!scope(user(actor), library).equals(expected))
      throw new ApiException(409, "统计权限或知识库信息已变化，请刷新后重试");
  }

  public Directory libraries(String actor, String q, long before) {
    if (q == null || q.length() > 100 || q.indexOf('\0') >= 0 || before < 1)
      throw new ApiException(400, "知识库筛选或分页无效");
    long id = user(actor);
    var rows =
        jdbc.query(
            librariesSql()
                + " AND l.id<? AND LOWER(l.name) LIKE LOWER(?) ESCAPE '!' ORDER BY l.id DESC LIMIT"
                + " 41",
            (r, n) -> new Library(r.getLong(1), r.getString(2), r.getString(3)),
            id,
            id,
            before,
            "%" + q.strip().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
    user(actor);
    var items = rows.stream().limit(40).toList();
    return new Directory(items, rows.size() > 40 ? items.getLast().id() : null);
  }

  private static final class Bucket {
    long documents, published, pending, drafts, effective, failed, bytes, recent;

    void add(long count, long size, long added, String status, String parse, String validity) {
      documents += count;
      bytes += size;
      recent += added;
      if ("PUBLISHED".equals(status)) published += count;
      if ("PENDING".equals(status)) pending += count;
      if ("DRAFT".equals(status)) drafts += count;
      if ("ACTIVE".equals(validity)) effective += count;
      if ("FAILED".equals(parse)) failed += count;
    }

    LibraryAssets row(Library l) {
      return new LibraryAssets(
          l.id(), l.name(), l.state(), documents, published, pending, drafts, effective, failed,
          bytes, recent);
    }
  }

  public Assets assets(String actor, Long library, int days) {
    days(days);
    var scope = lock(actor, library);
    long uid = user(actor);
    Instant time = now(), from = start(time, days);
    var trend = new TreeMap<LocalDate, Long>();
    for (int i = 0; i < days; i++) trend.put(from.atZone(ZONE).toLocalDate().plusDays(i), 0L);
    var total = new Bucket();
    var buckets = new LinkedHashMap<Long, Bucket>();
    scope.forEach(l -> buckets.put(l.id(), new Bucket()));
    var processing = new LinkedHashMap<String, Long>();
    for (String key : List.of("READY", "QUEUED", "RUNNING", "FAILED", "OTHER"))
      processing.put(key, 0L);
    var validity = new LinkedHashMap<String, Long>();
    for (String key :
        List.of("ACTIVE", "FUTURE", "EXPIRED", "SUPERSEDED", "NOT_READY", "UNPUBLISHED"))
      validity.put(key, 0L);
    if (!scope.isEmpty()) {
      var args = new ArrayList<Object>();
      scope.forEach(l -> args.add(l.id()));
      // Four validity comparisons, then current-window day and count, then membership and scope.
      for (int i = 0; i < 4; i++) args.add(Timestamp.from(time));
      args.add(Timestamp.from(from));
      args.add(Timestamp.from(from));
      args.add(uid);
      args.add(uid);
      scope.forEach(l -> args.add(l.id()));
      String query =
          DocumentValiditySql.forLibraries(scope.size())
              + " SELECT l.id,d.status,d.parse_state,CASE WHEN d.id IS NULL THEN 'NONE' WHEN"
              + " d.status<>'PUBLISHED' THEN 'UNPUBLISHED' WHEN d.parse_state<>'READY' THEN"
              + " 'NOT_READY' WHEN dm.effective_from>? THEN 'FUTURE' WHEN dm.expires_at<=? THEN"
              + " 'EXPIRED' WHEN "
              + DocumentValiditySql.superseded("d", "?")
              + " THEN 'SUPERSEDED' ELSE 'ACTIVE' END AS validity_bucket,CASE WHEN d.created_at>=?"
              + " THEN CAST(TIMESTAMPADD(HOUR,8,d.created_at) AS DATE) ELSE NULL END AS"
              + " created_day,COUNT(d.id) AS document_count,COALESCE(SUM(d.byte_size),0) AS"
              + " byte_count,COALESCE(SUM(CASE WHEN d.created_at>=? THEN 1 ELSE 0 END),0) AS"
              + " recent_count FROM knowledge_library l JOIN "
              + LibraryMembershipSql.FOR_USER
              + " m ON m.library_id=l.id LEFT JOIN knowledge_document d ON d.library_id=l.id AND "
              + ContentRepository.VISIBLE
              + " LEFT JOIN document_metadata dm ON dm.document_id=d.id WHERE l.id IN ("
              + marks(scope.size())
              + ") GROUP BY l.id,d.status,d.parse_state,validity_bucket,created_day";
      jdbc.query(
          query,
          (org.springframework.jdbc.core.RowCallbackHandler)
              r -> {
                long count = r.getLong("document_count");
                if (count == 0) return;
                String status = r.getString("status"),
                    parse = r.getString("parse_state"),
                    state = r.getString("validity_bucket");
                long size = r.getLong("byte_count"), added = r.getLong("recent_count");
                total.add(count, size, added, status, parse, state);
                buckets.get(r.getLong("id")).add(count, size, added, status, parse, state);
                processing.merge(processing.containsKey(parse) ? parse : "OTHER", count, Long::sum);
                validity.merge(state, count, Long::sum);
                var date = r.getDate("created_day");
                if (date != null && trend.containsKey(date.toLocalDate()))
                  trend.merge(date.toLocalDate(), count, Long::sum);
              },
          args.toArray());
    }
    check(actor, library, scope);
    return new Assets(
        time,
        from,
        ZONE.getId(),
        days,
        scope.size(),
        total.documents,
        total.published,
        total.pending,
        total.drafts,
        total.effective,
        total.failed,
        total.bytes,
        total.recent,
        processing,
        validity,
        trend.entrySet().stream().map(e -> new Day(e.getKey(), e.getValue())).toList(),
        scope.stream().map(l -> buckets.get(l.id()).row(l)).toList());
  }

  public Usage usage(String actor, Long library, int days) {
    days(days);
    var scope = lock(actor, library);
    Instant time = now(),
        from = start(time, days),
        collection =
            jdbc.queryForObject(
                    "SELECT started_at FROM usage_collection_state WHERE id=1", Timestamp.class)
                .toInstant();
    var trend = new TreeMap<LocalDate, long[]>();
    for (int i = 0; i < days; i++)
      trend.put(from.atZone(ZONE).toLocalDate().plusDays(i), new long[4]);
    long[] totals = new long[4], active = new long[3];
    if (!scope.isEmpty()) {
      var args = new ArrayList<Object>();
      for (var l : scope) args.add(l.id());
      args.add(Timestamp.from(start(time, Math.max(days, 30))));
      args.add(Timestamp.from(time));
      for (int n : List.of(1, 7, 30)) args.add(Timestamp.from(start(time, n)));
      args.add(Timestamp.from(from));
      String query =
          "WITH filtered_usage AS (SELECT actor_id,kind,zero_result,with_evidence,occurred_at FROM"
              + " usage_metric WHERE library_id IN ("
              + marks(scope.size())
              + ") AND occurred_at>=? AND occurred_at<=?),active_usage AS (SELECT COUNT(DISTINCT"
              + " CASE WHEN occurred_at>=? THEN actor_id ELSE NULL END) AS dau,COUNT(DISTINCT CASE"
              + " WHEN occurred_at>=? THEN actor_id ELSE NULL END) AS wau,COUNT(DISTINCT CASE WHEN"
              + " occurred_at>=? THEN actor_id ELSE NULL END) AS mau FROM filtered_usage) SELECT"
              + " CAST(TIMESTAMPADD(HOUR,8,e.occurred_at) AS DATE) AS"
              + " usage_day,e.kind,COUNT(e.actor_id) AS events,COALESCE(SUM(CASE WHEN"
              + " e.zero_result=TRUE THEN 1 ELSE 0 END),0) AS zero_count,COALESCE(SUM(CASE WHEN"
              + " e.with_evidence=TRUE THEN 1 ELSE 0 END),0) AS evidence_count,a.dau,a.wau,a.mau"
              + " FROM active_usage a LEFT JOIN filtered_usage e ON e.occurred_at>=? GROUP BY"
              + " usage_day,e.kind,a.dau,a.wau,a.mau";
      jdbc.query(
          query,
          (org.springframework.jdbc.core.RowCallbackHandler)
              r -> {
                active[0] = r.getLong("dau");
                active[1] = r.getLong("wau");
                active[2] = r.getLong("mau");
                if (r.getString("kind") == null) return;
                var values = trend.get(r.getDate("usage_day").toLocalDate());
                boolean search = "SEARCH".equals(r.getString("kind"));
                int count = search ? 0 : 2, extra = search ? 1 : 3;
                long n = r.getLong("events"),
                    x = r.getLong(search ? "zero_count" : "evidence_count");
                totals[count] += n;
                totals[extra] += x;
                if (values != null) {
                  values[count] += n;
                  values[extra] += x;
                }
              },
          args.toArray());
    }
    check(actor, library, scope);
    return new Usage(
        time,
        from,
        collection,
        ZONE.getId(),
        days,
        scope.size(),
        totals[0],
        totals[1],
        totals[2],
        totals[3],
        active[0],
        active[1],
        active[2],
        trend.entrySet().stream()
            .map(
                e ->
                    new UsageDay(
                        e.getKey(),
                        e.getValue()[0],
                        e.getValue()[1],
                        e.getValue()[2],
                        e.getValue()[3]))
            .toList());
  }
}
