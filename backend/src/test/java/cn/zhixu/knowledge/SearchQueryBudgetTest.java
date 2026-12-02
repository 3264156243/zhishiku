package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.search.FulltextSearchService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@Transactional
class SearchQueryBudgetTest {
  @Autowired ContentService content;
  @Autowired FulltextSearchService search;
  @Autowired ObjectMapper json;
  @MockitoSpyBean JdbcTemplate jdbc;

  record Statement(String sql, Object[] arguments) {}

  final List<Statement> statements = new ArrayList<>();
  String owner, editor;
  long library, first;
  boolean capture;
  Runnable afterSnippets;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Search query checks require the disposable database");
    }
    String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "budget_owner_" + suffix;
    editor = "budget_editor_" + suffix;
    for (String name : List.of(owner, editor))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,'USER')",
          name,
          name);
    library = content.createLibrary(owner, "查询预算" + suffix, "");
    content.member(owner, library, id(editor), "EDITOR");
    for (int index = 0; index < 50; index++) {
      long document =
          content.upload(
              editor,
              library,
              "预算命中" + index + ".txt",
              ("预算命中正文" + index + "😀".repeat(300)).getBytes(StandardCharsets.UTF_8));
      content.transition(editor, document, 0, "submit");
      content.transition(owner, document, 1, "approve");
      first = document;
    }
    doAnswer(
            call -> {
              String sql = call.getArgument(0);
              if (capture)
                statements.add(new Statement(sql, ((Object[]) call.getRawArguments()[2]).clone()));
              Object result = call.callRealMethod();
              if (capture && sql.contains("ROW_NUMBER()") && afterSnippets != null) {
                Runnable operation = afterSnippets;
                afterSnippets = null;
                operation.run();
              }
              return result;
            })
        .when(jdbc)
        .query(
            anyString(),
            org.mockito.ArgumentMatchers.<RowMapper<Object>>any(),
            any(Object[].class));
    doAnswer(
            call -> {
              if (capture)
                statements.add(
                    new Statement(
                        call.getArgument(0), ((Object[]) call.getRawArguments()[2]).clone()));
              return call.callRealMethod();
            })
        .when(jdbc)
        .queryForObject(
            anyString(), org.mockito.ArgumentMatchers.<Class<Object>>any(), any(Object[].class));
  }

  long id(String name) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
  }

  FulltextSearchService.Result find(int size) {
    return search.search(owner, "预算命中", library, null, null, 1, size, "exact");
  }

  @Test
  void pageSizeDoesNotIncreaseRoundTripsAndSnippetsUseOneAuthorizedBatch() throws Exception {
    capture = true;
    assertEquals(1, find(1).items().size());
    int small = statements.size();
    statements.clear();
    var result = find(50);
    assertEquals(50, result.total());
    assertEquals(50, result.items().size());
    assertEquals(
        small, statements.size(), "One-item and fifty-item pages must have equal SQL call counts");
    assertTrue(statements.size() <= 12, "Query budget must remain constant and bounded");
    assertEquals(1, statements.stream().filter(s -> s.sql().contains("ROW_NUMBER()")).count());
    assertTrue(
        result.items().stream()
            .allMatch(
                item ->
                    item.snippet().contains("正文")
                        && item.snippet().codePointCount(0, item.snippet().length()) <= 240));
    Path folder = Path.of("../docs/evidence");
    Files.createDirectories(folder);
    String engine = search.capabilities().fulltext() ? "mysql" : "h2";
    Files.writeString(
        folder.resolve("search-query-budget-" + engine + ".json"),
        json.writerWithDefaultPrettyPrinter()
            .writeValueAsString(
                Map.of(
                    "date",
                    java.time.LocalDate.now().toString(),
                    "engine",
                    engine,
                    "fixtureDocuments",
                    50,
                    "pageOneSqlCalls",
                    small,
                    "pageFiftySqlCalls",
                    statements.size(),
                    "sqlTemplates",
                    statements.stream().map(Statement::sql).toList(),
                    "boundValuesIncluded",
                    false)),
        StandardCharsets.UTF_8);
  }

  @Test
  void batchRecheckRejectsAnyCandidateWhoseAclWasTightenedBeforeReturn() {
    afterSnippets =
        () -> jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", first);
    capture = true;
    assertEquals(404, assertThrows(ApiException.class, () -> find(50)).status);
  }

  @Test
  void finalAccountCheckRejectsDisableDuringSnippetMaterialization() {
    afterSnippets = () -> jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username=?", owner);
    capture = true;
    assertEquals(401, assertThrows(ApiException.class, () -> find(50)).status);
  }

  @Test
  void actualGeneratedQueriesCanBeExplainedAndEvidenceContainsNoBoundValues() throws Exception {
    capture = true;
    var result = search.search(owner, "预算命中", library, null, null, 1, 20, "fulltext");
    assertEquals(50, result.total());
    capture = false;
    boolean mysql = search.capabilities().fulltext();
    var captured =
        statements.stream()
            .filter(
                statement ->
                    statement.sql().startsWith("WITH RECURSIVE")
                        || statement.sql().contains("ROW_NUMBER()")
                        || statement.sql().contains(" AND d.id IN ("))
            .toList();
    assertTrue(captured.size() >= 4);
    var plans = new ArrayList<Map<String, Object>>();
    for (var statement : captured) {
      var rows = jdbc.queryForList("EXPLAIN " + statement.sql(), statement.arguments());
      assertFalse(rows.isEmpty());
      if (mysql)
        plans.add(
            Map.of(
                "sqlTemplate",
                statement.sql(),
                "parameterCount",
                statement.arguments().length,
                "plan",
                rows));
    }
    if (mysql) {
      Path folder = Path.of("../docs/evidence");
      Files.createDirectories(folder);
      Files.writeString(
          folder.resolve("search-query-plans.json"),
          json.writerWithDefaultPrettyPrinter()
              .writeValueAsString(
                  Map.of(
                      "date",
                      java.time.LocalDate.now().toString(),
                      "engine",
                      "MySQL EXPLAIN (estimates only)",
                      "fixtureDocuments",
                      50,
                      "capturedQueries",
                      plans,
                      "queryCallsForPage20",
                      statements.size(),
                      "boundValuesIncluded",
                      false)),
          StandardCharsets.UTF_8);
    }
  }
}
