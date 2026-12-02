package cn.zhixu.knowledge.fixture;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Principal;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Read-only diagnostics for disposable round145 acceptance. Excluded from the production JAR. */
@RestController
@Profile("test & round145-fixture")
public class Round145EvidenceFixture {
  private final JdbcTemplate jdbc;

  public Round145EvidenceFixture(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @GetMapping("/api/admin/round145/baseline")
  public ResponseEntity<Map<String, Object>> baseline(Principal actor) throws Exception {
    guard(actor);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            Map.of(
                "schema",
                    jdbc.queryForObject(
                        "SELECT MAX(CAST(version AS INTEGER)) FROM flyway_schema_history WHERE"
                            + " success=TRUE",
                        Integer.class),
                "notes", jdbc.queryForObject("SELECT COUNT(*) FROM personal_note", Long.class),
                "users", jdbc.queryForObject("SELECT COUNT(*) FROM app_user", Long.class),
                "libraries",
                    jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_library", Long.class),
                "writingCalls",
                    jdbc.queryForObject("SELECT COUNT(*) FROM note_writing_call", Long.class)));
  }

  @GetMapping("/api/admin/round145/note/{id}")
  public ResponseEntity<Map<String, Object>> note(Principal actor, @PathVariable long id)
      throws Exception {
    guard(actor);
    var saved =
        jdbc.queryForObject(
            "SELECT version,title,content FROM personal_note WHERE id=?",
            (row, index) ->
                Map.of(
                    "version", row.getLong("version"),
                    "titleSha256", fingerprint(row.getString("title")),
                    "contentSha256", fingerprint(row.getString("content"))),
            id);
    var history =
        jdbc.query(
            "SELECT version,title,content FROM note_revision WHERE note_id=? ORDER BY version",
            (row, index) ->
                Map.of(
                    "version", row.getLong("version"),
                    "titleSha256", fingerprint(row.getString("title")),
                    "contentSha256", fingerprint(row.getString("content"))),
            id);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(Map.of("saved", saved, "history", history));
  }

  @GetMapping("/api/admin/round145/calls/{id}")
  public ResponseEntity<List<Map<String, Object>>> calls(Principal actor, @PathVariable long id)
      throws Exception {
    guard(actor);
    var rows =
        jdbc.queryForList(
            "SELECT"
                + " user_id,request_id,operation,engine_id,budget_month,simulated,state,input_tokens,output_tokens"
                + " FROM note_writing_call WHERE note_id=? ORDER BY started_at,request_id",
            id);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(rows);
  }

  @GetMapping("/api/admin/round146/sources/{id}")
  public ResponseEntity<List<Map<String, Object>>> writingSources(
      Principal actor, @PathVariable long id) throws Exception {
    guard(actor);
    var rows =
        jdbc.queryForList(
            "SELECT library_id,document_id,document_version FROM note_writing_source"
                + " WHERE note_id=? ORDER BY library_id,document_id,document_version",
            id);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(rows);
  }

  @GetMapping("/api/admin/round147/submission-sources/{id}")
  public ResponseEntity<Map<String, Object>> submissionSources(
      Principal actor, @PathVariable long id) throws Exception {
    guard(actor);
    var libraries =
        jdbc.queryForList(
            "SELECT source_library_id FROM document_provenance_library"
                + " WHERE document_id=? ORDER BY source_library_id",
            Long.class,
            id);
    var sources =
        jdbc.queryForList(
            "SELECT source_document_id,source_library_id,source_version,dependency_kind"
                + " FROM document_provenance_source WHERE document_id=?"
                + " ORDER BY source_library_id,source_document_id,source_version,dependency_kind",
            id);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(Map.of("libraries", libraries, "sources", sources));
  }

  private void guard(Principal actor) throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String database = connection.getMetaData().getURL().split(";", 2)[0];
      if (actor == null
          || !actor.getName().equals("round145_admin")
          || !database.equals("jdbc:h2:mem:round145"))
        throw new IllegalStateException("Disposable round145 fixture required");
    }
  }

  private static String fingerprint(String content) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(content.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }
}
