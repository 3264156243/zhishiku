package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ClassificationService;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.DocumentMetadataService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.search.FulltextSearchService;
import cn.zhixu.knowledge.search.FulltextSearchService.Filters;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@Import(SearchGovernanceTest.FixedTime.class)
@Transactional
class SearchGovernanceTest {
  static final Instant NOW = Instant.parse("2026-11-14T08:00:00Z");

  @TestConfiguration
  static class FixedTime {
    @Bean
    @Primary
    Clock searchGovernanceClock() {
      return Clock.fixed(NOW, ZoneOffset.UTC);
    }
  }

  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired DocumentMetadataService metadata;
  @Autowired GovernanceService governance;
  @Autowired ClassificationService classification;
  @Autowired FulltextSearchService search;
  @Autowired ObjectMapper mapper;
  String owner, editor, reader, secretAuthor, key;
  long library;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
      String address = connection.getMetaData().getURL();
      if (!address.startsWith("jdbc:h2:mem:")
          && !address.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException(
            "Search governance checks require the disposable test database");
    }
    String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "sg_owner_" + suffix;
    editor = "sg_editor_" + suffix;
    reader = "sg_reader_" + suffix;
    secretAuthor = "sg_secret_" + suffix;
    key = "治理查询" + suffix;
    for (String username : List.of(owner, editor, reader, secretAuthor))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,'USER')",
          username,
          username);
    library = content.createLibrary(owner, "搜索治理验证" + suffix, "");
    content.member(owner, library, id(editor), "EDITOR");
    content.member(owner, library, id(secretAuthor), "EDITOR");
    content.member(owner, library, id(reader), "READER");
  }

  long id(String username) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, username);
  }

  long document(String title) {
    return document(editor, title, "txt", true);
  }

  long document(String actor, String title, String extension, boolean publish) {
    long document =
        content.upload(
            actor,
            library,
            title + "." + extension,
            (key + " 正文 " + title + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
    if (publish) {
      content.transition(actor, document, 0, "submit");
      content.transition(owner, document, 1, "approve");
    }
    return document;
  }

  void validity(long document, Instant from, Instant until, Long replacement) {
    metadata.saveValidity(
        owner, document, from, until, replacement, content.read(owner, document).version());
  }

  FulltextSearchService.Result find(Filters filters) {
    return search.search(reader, key, library, null, null, 1, 50, "exact", filters);
  }

  Filters inactive() {
    return new Filters(null, null, null, null, "relevance", true);
  }

  int failure(Runnable operation) {
    return assertThrows(ApiException.class, operation::run).status;
  }

  List<Long> ids(FulltextSearchService.Result result) {
    return result.items().stream().map(FulltextSearchService.Item::id).toList();
  }

  void updated(long document, Instant time) {
    jdbc.update(
        "UPDATE document_metadata SET updated_at=? WHERE document_id=?",
        Timestamp.from(time),
        document);
  }

  @Test
  void
      defaultSearchExcludesInactiveDraftAndFailedDocumentsWhileExplicitHistoryKeepsAuthorization() {
    long active = document("生效制度"), future = document("未来制度"), expired = document("过期制度");
    validity(future, NOW.plusSeconds(60), null, null);
    validity(expired, null, NOW, null);
    document(editor, "未发布制度", "txt", false);
    long failed = document("失败制度");
    jdbc.update("UPDATE knowledge_document SET parse_state='FAILED' WHERE id=?", failed);
    assertEquals(List.of(active), ids(find(Filters.defaults())));
    var all = find(inactive());
    assertEquals(3, all.total());
    assertEquals(
        Map.of(active, "ACTIVE", future, "NOT_YET_EFFECTIVE", expired, "EXPIRED"),
        all.items().stream()
            .collect(
                Collectors.toMap(
                    FulltextSearchService.Item::id, FulltextSearchService.Item::validityState)));
  }

  @Test
  void effectiveFromIncludesTheExactMicrosecondAndExpiresAtExcludesIt() {
    long active = document("起点相等"), future = document("起点后一微秒"), expired = document("终点相等");
    validity(active, NOW, NOW.plusNanos(1000), null);
    validity(future, NOW.plusNanos(1000), null, null);
    validity(expired, NOW.minusNanos(1000), NOW, null);
    var current = find(Filters.defaults());
    assertEquals(List.of(active), ids(current));
    assertEquals("ACTIVE", current.items().getFirst().validityState());
    var states =
        find(inactive()).items().stream()
            .collect(
                Collectors.toMap(
                    FulltextSearchService.Item::id, FulltextSearchService.Item::validityState));
    assertEquals("NOT_YET_EFFECTIVE", states.get(future));
    assertEquals("EXPIRED", states.get(expired));
  }

  @Test
  void activeReplacementBeyondAnExpiredIntermediateSuppressesTheOldRoot() {
    long a = document("旧制度"), b = document("中间制度"), c = document("当前制度");
    validity(a, null, null, b);
    validity(b, NOW.minusSeconds(60), NOW, c);
    assertEquals(List.of(c), ids(find(Filters.defaults())));
    var states =
        find(inactive()).items().stream()
            .collect(
                Collectors.toMap(
                    FulltextSearchService.Item::id, FulltextSearchService.Item::validityState));
    assertEquals(Map.of(a, "SUPERSEDED", b, "EXPIRED", c, "ACTIVE"), states);
  }

  @Test
  void restrictedReplacementStillSupersedesOldTextWithoutLeakingItsTitleOrAuthor()
      throws Exception {
    long old = document("公开旧资料");
    long replacement = document(secretAuthor, "仅特定成员可见新资料", "md", true);
    validity(old, null, null, replacement);
    governance.access(
        owner,
        replacement,
        true,
        List.of(id(owner), id(secretAuthor)),
        content.read(owner, replacement).version());
    document(secretAuthor, "尚未批准的秘密资料", "txt", false);
    assertEquals(0, find(Filters.defaults()).total());
    var history = find(inactive());
    assertEquals(List.of(old), ids(history));
    assertEquals("SUPERSEDED", history.items().getFirst().validityState());
    String serialized = mapper.writeValueAsString(history);
    assertFalse(serialized.contains("仅特定成员可见新资料"));
    assertFalse(serialized.contains(secretAuthor));
    assertTrue(search.authors(reader, library, false).isEmpty());
    assertEquals(
        List.of(id(editor)),
        search.authors(reader, library, true).stream()
            .map(FulltextSearchService.Author::id)
            .toList());
    var relation = metadata.read(reader, old);
    assertTrue(relation.replacementRestricted());
    assertNull(relation.replacementDocumentId());
    assertNull(relation.replacementTitle());
  }

  @Test
  void typeAuthorAndHalfOpenUpdatedRangeComposeWithStableUpdateSorting() {
    long a = document(editor, "甲Markdown", "md", true);
    long b = document(editor, "乙Markdown", "md", true);
    long c = document("文本资料");
    long d = document(secretAuthor, "另一上传人", "md", true);
    updated(a, NOW);
    updated(b, NOW.plusNanos(1000));
    updated(c, NOW);
    updated(d, NOW);
    var filters = new Filters("md", id(editor), NOW, NOW.plusNanos(1000), "updated-desc", false);
    var filtered = find(filters);
    assertEquals(List.of(a), ids(filtered));
    assertEquals(NOW, filtered.items().getFirst().updatedAt());
    assertEquals("md", filtered.items().getFirst().fileType());
    assertEquals(editor, filtered.items().getFirst().authorName());
    assertEquals(
        List.of(b, d, c, a), ids(find(new Filters(null, null, null, null, "updated-desc", false))));
    assertEquals(
        List.of(d, c, a, b), ids(find(new Filters(null, null, null, null, "updated-asc", false))));
    var first =
        search.search(
            reader,
            key,
            library,
            null,
            null,
            1,
            2,
            "exact",
            new Filters(null, null, null, null, "updated-desc", false));
    var second =
        search.search(
            reader,
            key,
            library,
            null,
            null,
            2,
            2,
            "exact",
            new Filters(null, null, null, null, "updated-desc", false));
    assertEquals(List.of(b, d), ids(first));
    assertEquals(List.of(c, a), ids(second));
    assertEquals(4, first.total());
  }

  @Test
  void organizingADocumentTouchesItsUpdatedTimeForDateFiltering() {
    long document = document("归类更新资料");
    updated(document, NOW.minusSeconds(60));
    var filters = new Filters(null, null, NOW, NOW.plusSeconds(1), "updated-desc", false);
    assertEquals(0, find(filters).total());
    classification.organize(
        editor, document, null, List.of(), content.read(editor, document).version());
    assertEquals(List.of(document), ids(find(filters)));
    assertEquals(NOW, find(filters).items().getFirst().updatedAt());
  }

  @Test
  void legacyKeywordSearchSharesDefaultEffectiveScope() {
    long active = document("旧入口现行资料"), expired = document("旧入口过期资料"), future = document("旧入口未来资料");
    validity(expired, null, NOW, null);
    validity(future, NOW.plusSeconds(60), null, null);
    assertEquals(
        List.of(active), content.search(reader, key).stream().map(row -> row.id()).toList());
  }

  @Test
  void filterValidationAndAuthorOptionsHonorCurrentAccountAndLibraryScope() {
    document("筛选验证资料");
    assertEquals(
        400, failure(() -> find(new Filters("exe", null, null, null, "relevance", false))));
    assertEquals(400, failure(() -> find(new Filters(null, 0L, null, null, "relevance", false))));
    assertEquals(400, failure(() -> find(new Filters(null, null, NOW, NOW, "relevance", false))));
    assertEquals(
        400,
        failure(
            () ->
                find(
                    new Filters(
                        null,
                        null,
                        Instant.parse("0999-01-01T00:00:00Z"),
                        null,
                        "relevance",
                        false))));
    assertEquals(
        400, failure(() -> find(new Filters(null, null, null, null, "unsafe-sort", false))));
    assertEquals(0, find(new Filters(null, id(owner), null, null, "relevance", false)).total());
    long forbidden = content.createLibrary(owner, "读者未加入的库", "");
    assertEquals(404, failure(() -> search.authors(reader, forbidden, false)));
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", reader);
    assertEquals(403, failure(() -> search.authors(reader, library, false)));
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE username=?", reader);
    assertEquals(401, failure(() -> search.authors(reader, library, false)));
  }
}
