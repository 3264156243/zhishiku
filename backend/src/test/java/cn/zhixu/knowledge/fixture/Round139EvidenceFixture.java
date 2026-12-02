package cn.zhixu.knowledge.fixture;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Principal;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Read-only diagnostics on the named disposable fixture; never included in the production JAR. */
@RestController
@Profile("round139-fixture")
public class Round139EvidenceFixture {
  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;

  public Round139EvidenceFixture(JdbcTemplate jdbc, ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.mapper = mapper;
  }

  private void guard(Principal actor) throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      if (actor == null
          || !actor.getName().equals("round139_admin")
          || !connection.getMetaData().getURL().split(";", 2)[0].equals("jdbc:h2:mem:round139"))
        throw new IllegalStateException("Disposable round139 fixture required");
    }
  }

  @GetMapping("/api/admin/round139/baseline")
  public Object baseline(Principal actor) throws Exception {
    guard(actor);
    return Map.of(
        "schema",
        jdbc.queryForObject(
            "SELECT MAX(CAST(version AS INTEGER)) FROM flyway_schema_history WHERE success=TRUE",
            Integer.class),
        "libraries",
        jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_library", Long.class),
        "documents",
        jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_document", Long.class),
        "conversations",
        jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_conversation", Long.class),
        "turns",
        jdbc.queryForObject("SELECT COUNT(*) FROM conversation_turn", Long.class));
  }

  @GetMapping("/api/admin/round139/evidence/{conversation}")
  public Object evidence(Principal actor, @PathVariable long conversation) throws Exception {
    guard(actor);
    var turns = new ArrayList<Map<String, Object>>();
    for (var row :
        jdbc.queryForList(
            "SELECT id,engine,strategy,evidence_json,answer_scope_json,model_citations_json,"
                + "prompt_source,prompt_revision FROM conversation_turn WHERE conversation_id=?"
                + " ORDER BY id LIMIT 50",
            conversation)) {
      var turn = new LinkedHashMap<String, Object>();
      for (var field :
          new String[] {"id", "engine", "strategy", "prompt_source", "prompt_revision"})
        turn.put(field, row.get(field));
      for (var field :
          new String[] {"evidence_json", "answer_scope_json", "model_citations_json"}) {
        var value = row.get(field);
        String encoded =
            value instanceof java.sql.Clob clob
                ? clob.getSubString(1, Math.toIntExact(clob.length()))
                : value == null ? null : value.toString();
        turn.put(field, encoded == null ? null : mapper.readTree(encoded));
      }
      turns.add(turn);
    }
    return Map.of("items", turns);
  }

  @GetMapping("/api/admin/round139/note/{id}")
  public org.springframework.http.ResponseEntity<Object> noteFingerprint(
      Principal actor, @PathVariable long id) throws Exception {
    guard(actor);
    var result =
        jdbc.queryForObject(
            "SELECT id,version,title,content FROM personal_note WHERE id=?",
            (row, index) -> {
              var values = new LinkedHashMap<String, Object>();
              values.put("id", row.getLong("id"));
              values.put("version", row.getLong("version"));
              String content = row.getString("content");
              values.put("contentLength", content.length());
              values.put("contentSha256", fingerprint(content));
              values.put("titleSha256", fingerprint(row.getString("title")));
              return (Object) values;
            },
            id);
    return org.springframework.http.ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(result);
  }

  private String fingerprint(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }
}
