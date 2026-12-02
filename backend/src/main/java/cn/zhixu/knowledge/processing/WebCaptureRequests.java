package cn.zhixu.knowledge.processing;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** All claim/complete operations run under the caller's library lock and transaction. */
final class WebCaptureRequests {
  record Claim(
      long library, long actorId, String key, String token, WebCaptureService.Result replay) {}

  private final JdbcTemplate jdbc;
  private final ContentService content;

  WebCaptureRequests(JdbcTemplate jdbc, ContentService content) {
    this.jdbc = jdbc;
    this.content = content;
  }

  static String key(String input) {
    if (input == null) return UUID.randomUUID().toString();
    try {
      String normalized = UUID.fromString(input).toString();
      if (normalized.equalsIgnoreCase(input)) return normalized;
    } catch (IllegalArgumentException ignored) {
    }
    throw new ApiException(400, "采集请求编号需为标准 UUID");
  }

  private Instant now() {
    return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class).toInstant();
  }

  private String hash(String source) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  Claim begin(String actor, long actorId, long library, String key, String source) {
    String payload = hash(source);
    var rows =
        jdbc.query(
            "SELECT payload_hash,state,lease_until,document_id FROM web_capture_request"
                + " WHERE library_id=? AND actor_id=? AND request_key=? FOR UPDATE",
            (row, index) ->
                new Object[] {
                  row.getString(1),
                  row.getString(2),
                  row.getTimestamp(3),
                  row.getObject(4, Long.class)
                },
            library,
            actorId,
            key);
    Instant at = now();
    if (!rows.isEmpty()) {
      var old = rows.getFirst();
      if (!payload.equals(old[0])) throw new ApiException(409, "该请求编号已用于其他网页，请重新发起采集");
      if ("SUCCEEDED".equals(old[1])) {
        long document = (Long) old[3];
        content.read(actor, document);
        var result =
            jdbc.query(
                "SELECT title,source_url,final_url,captured_at FROM web_capture_result WHERE"
                    + " document_id=?",
                (row, index) ->
                    new WebCaptureService.Result(
                        document,
                        row.getString(1),
                        row.getString(2),
                        row.getString(3),
                        row.getTimestamp(4).toInstant(),
                        true),
                document);
        if (result.isEmpty()) throw new ApiException(409, "采集记录不可用，请从资料列表查看");
        return new Claim(library, actorId, key, null, result.getFirst());
      }
      if ("RUNNING".equals(old[1]) && ((Timestamp) old[2]).toInstant().isAfter(at))
        throw new ApiException(409, "该次采集正在处理中，请稍后重试");
    }
    String token = UUID.randomUUID().toString();
    if (rows.isEmpty()) {
      jdbc.update(
          "INSERT INTO"
              + " web_capture_request(library_id,actor_id,request_key,payload_hash,state,lease_token,lease_until)"
              + " VALUES (?,?,?,?,'RUNNING',?,?)",
          library,
          actorId,
          key,
          payload,
          token,
          Timestamp.from(at.plusSeconds(60)));
    } else {
      jdbc.update(
          "UPDATE web_capture_request SET"
              + " state='RUNNING',lease_token=?,lease_until=?,updated_at=CURRENT_TIMESTAMP(6) WHERE"
              + " library_id=? AND actor_id=? AND request_key=?",
          token,
          Timestamp.from(at.plusSeconds(60)),
          library,
          actorId,
          key);
    }
    return new Claim(library, actorId, key, token, null);
  }

  void requireActive(Claim claim) {
    var active =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM web_capture_request WHERE library_id=? AND actor_id=? AND"
                + " request_key=? AND state='RUNNING' AND lease_token=? AND"
                + " lease_until>CURRENT_TIMESTAMP(6)",
            Integer.class,
            claim.library(),
            claim.actorId(),
            claim.key(),
            claim.token());
    if (active != 1) throw new ApiException(409, "采集执行已过期，请重试同一次采集");
  }

  void complete(Claim claim, WebCaptureService.Result result) {
    jdbc.update(
        "INSERT INTO web_capture_result(document_id,title,source_url,final_url,captured_at) VALUES"
            + " (?,?,?,?,?)",
        result.documentId(),
        result.title(),
        result.source(),
        result.finalUrl(),
        Timestamp.from(result.capturedAt()));
    if (jdbc.update(
            "UPDATE web_capture_request SET"
                + " state='SUCCEEDED',document_id=?,lease_token=NULL,lease_until=NULL,updated_at=CURRENT_TIMESTAMP(6)"
                + " WHERE library_id=? AND actor_id=? AND request_key=? AND state='RUNNING' AND"
                + " lease_token=? AND lease_until>CURRENT_TIMESTAMP(6)",
            result.documentId(),
            claim.library(),
            claim.actorId(),
            claim.key(),
            claim.token())
        != 1) throw new ApiException(409, "采集执行已过期，请重试同一次采集");
  }

  void fail(Claim claim) {
    jdbc.update(
        "UPDATE web_capture_request SET"
            + " state='FAILED',lease_token=NULL,lease_until=NULL,updated_at=CURRENT_TIMESTAMP(6)"
            + " WHERE library_id=? AND actor_id=? AND request_key=? AND state='RUNNING' AND"
            + " lease_token=?",
        claim.library(),
        claim.actorId(),
        claim.key(),
        claim.token());
  }
}
