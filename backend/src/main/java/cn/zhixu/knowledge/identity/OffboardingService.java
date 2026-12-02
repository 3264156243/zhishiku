package cn.zhixu.knowledge.identity;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.GovernanceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OffboardingService {
  public record Person(
      long id, String username, String displayName, boolean enabled, long version) {}

  public record Asset(long id, String name, String state, long version) {}

  public record Snapshot(Person source, Person successor, long ownedTotal, List<Asset> libraries) {}

  public record Selected(long id, long version) {}

  public record Request(
      String requestId,
      long successorId,
      long sourceVersion,
      long successorVersion,
      List<Selected> libraries) {}

  public record Result(
      String requestId,
      long sourceId,
      long successorId,
      List<Long> libraryIds,
      Instant completedAt,
      boolean replayed) {}

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final ContentService content;
  private final GovernanceService governance;
  private final AuditService audit;
  private final ObjectMapper mapper;
  private final Clock clock;

  public OffboardingService(
      JdbcTemplate jdbc,
      AccountService accounts,
      ContentService content,
      GovernanceService governance,
      AuditService audit,
      ObjectMapper mapper,
      Clock clock) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.content = content;
    this.governance = governance;
    this.audit = audit;
    this.mapper = mapper;
    this.clock = clock;
  }

  private Person person(long id) {
    var rows =
        jdbc.query(
            "SELECT id,username,display_name,enabled,auth_version FROM app_user WHERE id=?",
            (r, i) ->
                new Person(
                    r.getLong(1), r.getString(2), r.getString(3), r.getBoolean(4), r.getLong(5)),
            id);
    if (rows.isEmpty()) throw ApiException.hidden();
    return rows.getFirst();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Snapshot snapshot(String actor, long source, Long successor) {
    accounts.requireAdmin(actor);
    var from = person(source);
    Person to = successor == null ? null : person(successor);
    if (to != null && (!to.enabled() || to.id() == source))
      throw new ApiException(400, "请选择其他已启用账号接任");
    var assets =
        jdbc.query(
            "SELECT id,name,state,version FROM knowledge_library WHERE owner_id=?"
                + " AND library_type<>'PERSONAL' ORDER BY id DESC"
                + " LIMIT 200",
            (r, i) -> new Asset(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4)),
            source);
    long total =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_library WHERE owner_id=? AND library_type<>'PERSONAL'",
            Long.class,
            source);
    accounts.requireAdmin(actor);
    return new Snapshot(from, to, total, assets);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Result apply(String actor, long source, Request input) {
    accounts.requireAdmin(actor);
    if (input == null
        || input.requestId() == null
        || !input.requestId().matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
        || input.successorId() < 1
        || input.successorId() == source
        || source < 1
        || input.sourceVersion() < 0
        || input.successorVersion() < 0
        || input.libraries() == null
        || input.libraries().isEmpty()
        || input.libraries().size() > 20
        || input.libraries().stream()
            .anyMatch(row -> row == null || row.id() < 1 || row.version() < 0)
        || input.libraries().stream().map(Selected::id).distinct().count()
            != input.libraries().size()) throw new ApiException(400, "交接参数无效，每批请选择1至20个活动知识库");
    jdbc.queryForObject("SELECT id FROM organization_guard WHERE id=1 FOR UPDATE", Integer.class);
    var administrator = accounts.require(actor);
    accounts.requireAdmin(actor);
    if (administrator.id() == source) throw new ApiException(400, "不能在此停用当前管理员自身");
    var ordered =
        input.libraries().stream().sorted(Comparator.comparingLong(Selected::id)).toList();
    String hash;
    try {
      hash =
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(
                          mapper.writeValueAsBytes(
                              List.of(
                                  source,
                                  input.successorId(),
                                  input.sourceVersion(),
                                  input.successorVersion(),
                                  ordered))));
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot encode offboarding request", failure);
    }
    var previous =
        jdbc.query(
            "SELECT actor_id,source_id,successor_id,payload_hash,library_ids,completed_at FROM"
                + " account_offboarding WHERE request_id=?",
            (r, i) ->
                new Object[] {
                  r.getLong(1),
                  r.getLong(2),
                  r.getLong(3),
                  r.getString(4),
                  r.getString(5),
                  r.getTimestamp(6).toInstant()
                },
            input.requestId());
    if (!previous.isEmpty()) {
      var row = previous.getFirst();
      if (!row[0].equals(administrator.id())
          || !row[1].equals(source)
          || !row[2].equals(input.successorId())
          || !row[3].equals(hash)) throw ApiException.conflict();
      try {
        List<Long> ids =
            mapper.readValue(
                (String) row[4],
                mapper.getTypeFactory().constructCollectionType(List.class, Long.class));
        return new Result(
            input.requestId(), source, input.successorId(), ids, (Instant) row[5], true);
      } catch (java.io.IOException invalid) {
        throw new IllegalStateException("Invalid offboarding history", invalid);
      }
    }
    accounts.lockAuthorizations(List.of(source, input.successorId()));
    accounts.requireAdmin(actor);
    var from = person(source);
    var to = person(input.successorId());
    if (!to.enabled()) throw new ApiException(409, "接任账号已停用，请重新选择");
    if (from.version() != input.sourceVersion() || to.version() != input.successorVersion())
      throw ApiException.conflict();
    // Every selected row must still belong to the source before any writes start.
    for (var selected : ordered) {
      if (jdbc.queryForObject(
              "SELECT COUNT(*) FROM knowledge_library WHERE id=? AND owner_id=? AND state='ACTIVE'"
                  + " AND library_type<>'PERSONAL'"
                  + " AND version=?",
              Long.class,
              selected.id(),
              source,
              selected.version())
          != 1) throw ApiException.conflict();
    }
    for (var selected : ordered) {
      if (jdbc.queryForObject(
              "SELECT COUNT(*) FROM library_member WHERE library_id=? AND user_id=?",
              Long.class,
              selected.id(),
              to.id())
          == 0) content.member(actor, selected.id(), to.id(), "READER", false);
      governance.transferOwner(actor, selected.id(), to.id(), selected.version());
      content.revoke(actor, selected.id(), source);
    }
    if (from.enabled()) accounts.enabled(actor, source, false);
    Instant at = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    var ids = ordered.stream().map(Selected::id).toList();
    String encoded;
    try {
      encoded = mapper.writeValueAsString(ids);
    } catch (java.io.IOException invalid) {
      throw new IllegalStateException(invalid);
    }
    jdbc.update(
        "INSERT INTO"
            + " account_offboarding(request_id,actor_id,source_id,successor_id,payload_hash,library_ids,completed_at)"
            + " VALUES (?,?,?,?,?,?,?)",
        input.requestId(),
        administrator.id(),
        source,
        to.id(),
        hash,
        encoded,
        Timestamp.from(at));
    audit.record(
        actor, "ACCOUNT_OFFBOARDED", "USER", source + ":" + to.id() + ":" + input.requestId());
    accounts.requireAdmin(actor);
    return new Result(input.requestId(), source, to.id(), ids, at, false);
  }
}
