package cn.zhixu.knowledge.fixture;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.Principal;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Test-classpath diagnostic for the named disposable in-memory fixture only. */
@RestController
@Profile("round128-fixture")
public class Round128EvidenceFixture {
  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;

  public Round128EvidenceFixture(JdbcTemplate jdbc, ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.mapper = mapper;
  }

  @GetMapping("/api/admin/round128-evidence/{conversation}")
  public Object evidence(Principal actor, @PathVariable long conversation) throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      if (actor == null
          || !actor.getName().equals("round128_admin")
          || !connection.getMetaData().getURL().startsWith("jdbc:h2:mem:round128")) {
        throw new IllegalStateException("Disposable round128 fixture required");
      }
    }
    String encoded =
        jdbc.queryForObject(
            "SELECT evidence_json FROM conversation_turn WHERE conversation_id=? ORDER BY id DESC"
                + " LIMIT 1",
            String.class,
            conversation);
    return mapper.readTree(encoded);
  }
}
