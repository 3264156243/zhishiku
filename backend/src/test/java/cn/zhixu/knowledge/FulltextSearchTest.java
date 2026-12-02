package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ClassificationService;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.content.RevisionService;
import cn.zhixu.knowledge.search.FulltextSearchService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
class FulltextSearchTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired RevisionService revisions;
  @Autowired GovernanceService governance;
  @Autowired ClassificationService classification;
  @Autowired FulltextSearchService search;
  @Autowired ObjectMapper mapper;
  long library;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
      String address = connection.getMetaData().getURL();
      if (!address.startsWith("jdbc:h2:mem:")
          && !address.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException(
            "Search regressions require the dedicated disposable test database");
    }
    jdbc.update("UPDATE department SET parent_id=NULL");
    jdbc.update("UPDATE library_folder SET parent_id=NULL");
    for (String table :
        List.of(
            "document_provenance_source",
            "document_provenance_library",
            "note_library_submission",
            "personal_note_origin",
            "personal_note_tag",
            "personal_note_folder",
            "personal_note_group",
            "conversation_turn",
            "knowledge_conversation",
            "personal_document_favorite",
            "personal_search_history",
            "library_reminder_policy",
            "document_metadata_history",
            "governance_todo_acknowledgement",
            "document_metadata",
            "document_search_chunk",
            "audit_event",
            "note_revision",
            "personal_note",
            "document_tag",
            "document_text_chunk",
            "revision_text_chunk",
            "document_revision",
            "document_acl",
            "document_task",
            "upload_chunk",
            "upload_session",
            "knowledge_document",
            "library_tag",
            "library_folder",
            "library_member",
            "knowledge_library",
            "password_history",
            "app_user",
            "department")) jdbc.update("DELETE FROM " + table);
    for (String username :
        List.of(
            "search_owner", "search_editor", "search_reader", "search_outsider", "search_admin"))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          username,
          username,
          username.equals("search_admin") ? "ADMIN" : "USER");
    library = content.createLibrary("search_owner", "全文检索验证库", "");
    content.member("search_owner", library, id("search_editor"), "EDITOR");
    content.member("search_owner", library, id("search_reader"), "READER");
  }

  long id(String username) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, username);
  }

  long libraryVersion() {
    return jdbc.queryForObject(
        "SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
  }

  long upload(String title, String body) {
    return content.upload(
        "search_editor", library, title + ".txt", body.getBytes(StandardCharsets.UTF_8));
  }

  void publish(long document) {
    long version = content.read("search_editor", document).version();
    content.transition("search_editor", document, version, "submit");
    content.transition("search_owner", document, version + 1, "approve");
  }

  FulltextSearchService.Result find(String actor, String term) {
    return search.search(actor, term, null, null, null, 1, 20, "fulltext");
  }

  FulltextSearchService.Result exact(String actor, String term) {
    return search.search(actor, term, null, null, null, 1, 20, "exact");
  }

  RevisionService.Revision revision(long document, long number) {
    return revisions.list("search_owner", document).stream()
        .filter(row -> row.number() == number)
        .findFirst()
        .orElseThrow();
  }

  void publishRevision(long document, long number) {
    revisions.transition(
        "search_editor", document, number, revision(document, number).version(), "submit");
    revisions.transition(
        "search_owner", document, number, revision(document, number).version(), "approve");
  }

  @Test
  void singleDocumentAndTitleBodyCommonTermsRemainSearchable() {
    long document = upload("知识管理", "知识管理");
    publish(document);
    var result = find("search_reader", "知识管理");
    assertEquals(1, result.total());
    assertEquals(document, result.items().getFirst().id());
    assertTrue(
        List.of("mysql-ngram", "mysql-contains-compat", "contains-zero-score", "h2-test-double")
            .contains(result.engine()));
    assertEquals(1, exact("search_reader", "知识管理").total());
  }

  @Test
  void separateTermsAcrossChunksKeepPermissionsAndMetadataInCompatibilitySearch() {
    long target = upload("跨块验收", "星际方案" + "企".repeat(16000) + "归档预算");
    publish(target);
    var result = find("search_reader", "星际方案 归档预算");
    assertEquals(1, result.total());
    assertEquals(target, result.items().getFirst().id());
    assertEquals(0, find("search_outsider", "星际方案 归档预算").total());
    if (search.capabilities().engine().equals("mysql-contains-compat")) {
      assertFalse(search.capabilities().fulltext());
      assertEquals("mysql-contains-compat", result.engine());
    }
  }

  @Test
  void unpublishedContentIsAbsentEvenForItsAuthor() {
    long document = upload("保密检索词", "尚未发布的保密检索词");
    assertEquals(0, find("search_editor", "保密检索词").total());
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=?",
            Long.class,
            document));
    content.transition("search_editor", document, 0, "submit");
    assertEquals(0, find("search_owner", "保密检索词").total());
    content.transition("search_owner", document, 1, "approve");
    assertEquals(1, find("search_reader", "保密检索词").total());
  }

  @Test
  void multipleWordsCanMatchTitleAndDifferentBodyChunks() {
    long document = upload("跨界标题", "甲".repeat(65534) + "跨段检索词😀" + "乙".repeat(70000) + "尾部标识");
    publish(document);
    assertEquals(document, find("search_reader", "跨界标题 尾部标识").items().getFirst().id());
    assertEquals(1, find("search_reader", "跨段检索词").total());
    assertEquals(1, exact("search_reader", "跨段检索词😀").total());
    assertTrue(
        jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=?",
                Long.class,
                document)
            > 2);
  }

  @Test
  void membershipAndDocumentAclFilterTotalAndSnippet() throws Exception {
    long visible = upload("公开资料", "可信知识库Alpha");
    publish(visible);
    long restricted = upload("受限资料", "可信知识库Beta");
    publish(restricted);
    governance.access(
        "search_owner",
        restricted,
        true,
        List.of(id("search_owner")),
        content.read("search_owner", restricted).version());
    var reader = find("search_reader", "可信知识库");
    assertEquals(1, reader.total());
    assertEquals(visible, reader.items().getFirst().id());
    assertFalse(mapper.writeValueAsString(reader).contains("Beta"));
    assertEquals(2, find("search_owner", "可信知识库").total());
    assertEquals(0, find("search_admin", "可信知识库").total());
    assertEquals(0, find("search_outsider", "可信知识库").total());
    content.revoke("search_owner", library, id("search_reader"));
    assertEquals(0, find("search_reader", "可信知识库").total());
    assertEquals(
        404,
        assertThrows(
                ApiException.class,
                () ->
                    search.search("search_reader", "可信知识库", library, null, null, 1, 20, "fulltext"))
            .status);
  }

  @Test
  void archivedAndRecycledLibraryResultsHonorCurrentState() {
    long document = upload("档案制度", "归档后的业务制度");
    publish(document);
    governance.lifecycle("search_owner", library, "archive", libraryVersion());
    assertEquals(1, find("search_reader", "业务制度").total());
    governance.lifecycle("search_owner", library, "delete", libraryVersion());
    assertEquals(0, find("search_reader", "业务制度").total());
    governance.lifecycle("search_owner", library, "restore", libraryVersion());
    assertEquals(1, find("search_reader", "业务制度").total());
  }

  @Test
  void documentRecycleEvictsIndexAndRestoreRebuildsInTheSameTransaction() {
    long document = upload("可恢复制度", "回收恢复检索内容");
    publish(document);
    long count =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=?", Long.class, document);
    long version = content.read("search_owner", document).version();
    governance.deleteDocument("search_owner", document, version);
    assertEquals(0, find("search_reader", "恢复检索").total());
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=?",
            Long.class,
            document));
    governance.restoreDocument("search_owner", document, version + 1);
    assertEquals(1, find("search_reader", "恢复检索").total());
    assertEquals(
        count,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=?",
            Long.class,
            document));
  }

  @Test
  void filtersRequireMatchingLibraryFolderAndTag() {
    long document = upload("过滤资料", "联合筛选资料");
    publish(document);
    long folder = classification.folder("search_editor", library, null, "目录", null, 0);
    long tag = classification.tag("search_editor", library, null, "标签", 0);
    classification.organize(
        "search_editor",
        document,
        folder,
        List.of(tag),
        content.read("search_editor", document).version());
    assertEquals(
        1, search.search("search_reader", "联合筛选", library, folder, tag, 1, 20, "fulltext").total());
    assertEquals(
        0, search.search("search_reader", "联合筛选", library, 0L, tag, 1, 20, "exact").total());
    long foreign = content.createLibrary("search_owner", "另一知识库", "");
    long foreignTag = classification.tag("search_owner", foreign, null, "外库标签", 0);
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () ->
                    search.search(
                        "search_reader", "联合筛选", library, folder, foreignTag, 1, 20, "fulltext"))
            .status);
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () -> search.search("search_reader", "联合筛选", null, folder, null, 1, 20, "fulltext"))
            .status);
  }

  @Test
  void approvedRevisionAndRestoreAtomicallyReplaceCurrentSearchText() {
    long document = upload("版本资料", "旧版北极资料");
    publish(document);
    long next =
        revisions.create(
            "search_editor",
            document,
            content.read("search_editor", document).version(),
            "新版.txt",
            "新版星云资料".getBytes(StandardCharsets.UTF_8),
            "");
    assertEquals(1, find("search_reader", "旧版北极").total());
    assertEquals(0, find("search_editor", "新版星云").total());
    publishRevision(document, next);
    assertEquals(0, find("search_reader", "旧版北极").total());
    assertEquals(1, find("search_reader", "新版星云").total());
    long restored =
        revisions.restore(
            "search_editor", document, 1, content.read("search_editor", document).version());
    assertEquals(1, find("search_reader", "新版星云").total());
    publishRevision(document, restored);
    assertEquals(1, find("search_reader", "旧版北极").total());
    assertEquals(0, find("search_reader", "新版星云").total());
    var plan = revisions.retention("search_owner", document, 1);
    revisions.cleanup("search_owner", document, plan.documentVersion(), 1, plan.candidates());
    assertEquals(1, find("search_reader", "旧版北极").total());
  }

  @Test
  void explicitAndAutomaticContainsModesTreatSymbolsLiterally() {
    long document = upload("字符资料", "中😀价格100%_，技术说明");
    publish(document);
    assertEquals("contains-explicit", exact("search_reader", "100%_").engine());
    assertEquals(1, exact("search_reader", "100%_").total());
    var shortResult = find("search_reader", "中");
    assertEquals("contains-short-query", shortResult.engine());
    assertEquals(1, shortResult.total());
    var symbolResult = find("search_reader", "😀");
    assertEquals("contains-symbol-query", symbolResult.engine());
    assertEquals(1, symbolResult.total());
    assertEquals(0, exact("search_reader", "' OR 1=1 --").total());
  }

  @Test
  void paginationCountsAuthorizedDocumentsOnceAndIsStable() {
    for (int number = 0; number < 23; number++) {
      long document = upload("分页资料" + number, "分页批准统一内容" + number);
      publish(document);
    }
    var first = search.search("search_reader", "分页批准", null, null, null, 1, 10, "fulltext");
    var second = search.search("search_reader", "分页批准", null, null, null, 2, 10, "fulltext");
    assertEquals(23, first.total());
    assertEquals(10, first.items().size());
    assertEquals(10, second.items().size());
    var ids = new HashSet<>(first.items().stream().map(item -> item.id()).toList());
    assertTrue(second.items().stream().noneMatch(item -> ids.contains(item.id())));
    assertEquals(
        first.items(),
        search.search("search_reader", "分页批准", null, null, null, 1, 10, "fulltext").items());
  }

  @Test
  void rapidPublicationsKeepEveryLiteralChineseMatchVisible() {
    for (int number = 1; number <= 23; number++) {
      long document = upload("差旅制度" + number, "差旅住宿标准" + number + "元，需要审批。");
      publish(document);
    }
    long other = upload("财务核算制度", "财务核算流程");
    publish(other);
    var result = find("search_reader", "差旅");
    assertEquals(23, result.total());
    assertEquals(20, result.items().size());
    assertTrue(result.items().stream().allMatch(item -> item.snippet().contains("差旅")));
    assertEquals(
        3,
        search.search("search_reader", "差旅", null, null, null, 2, 20, "fulltext").items().size());
  }

  @Test
  void membershipRevokedWhileSearchWaitsForLibraryLockCannotLeakResults() throws Exception {
    long document = upload("撤权并发", "撤权同步检索资料");
    publish(document);
    var transaction =
        new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                jdbc.getDataSource()));
    var started = new java.util.concurrent.CountDownLatch(1);
    try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var pending =
          transaction.execute(
              status -> {
                jdbc.queryForObject(
                    "SELECT id FROM knowledge_library WHERE id=? FOR UPDATE", Long.class, library);
                var result =
                    executor.submit(
                        () -> {
                          started.countDown();
                          return find("search_reader", "撤权同步");
                        });
                try {
                  assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS));
                  Thread.sleep(200);
                  assertFalse(result.isDone());
                } catch (InterruptedException failure) {
                  throw new RuntimeException(failure);
                }
                jdbc.update(
                    "DELETE FROM library_member WHERE library_id=? AND user_id=?",
                    library,
                    id("search_reader"));
                return result;
              });
      var result = pending.get(10, java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(0, result.total());
      assertTrue(result.items().isEmpty());
    }
  }

  @Test
  void queryValidationAndAccountStatusApplyToSearch() {
    assertEquals(0, find("search_reader", "   ").total());
    assertEquals(
        400,
        assertThrows(ApiException.class, () -> find("search_reader", "😀".repeat(257))).status);
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () -> search.search("search_reader", "词", null, null, null, 0, 20, "fulltext"))
            .status);
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () -> search.search("search_reader", "词", null, null, null, 1, 51, "fulltext"))
            .status);
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () -> search.search("search_reader", "词", null, null, null, 1, 20, "invalid"))
            .status);
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE id=?", id("search_reader"));
    assertEquals(403, assertThrows(ApiException.class, () -> find("search_reader", "词")).status);
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE id=?",
        id("search_reader"));
    assertEquals(401, assertThrows(ApiException.class, () -> find("search_reader", "词")).status);
  }

  @Test
  void snippetsRemainBoundedUnicodeTextAndNeverExposeStorageIdentifiers() throws Exception {
    long document = upload("摘要资料", "😀".repeat(100) + "目标检索词<script>标记</script>" + "界".repeat(400));
    publish(document);
    var result = find("search_reader", "目标检索词");
    String snippet = result.items().getFirst().snippet();
    assertTrue(snippet.codePointCount(0, snippet.length()) <= 240);
    assertTrue(snippet.contains("目标检索词"));
    assertTrue(snippet.contains("<script>"));
    String serialized = mapper.writeValueAsString(result);
    assertFalse(serialized.contains("objectKey"));
    assertFalse(serialized.contains("originalData"));
    assertEquals(50, search.capabilities().maxPageSize());
    assertEquals(256, search.capabilities().maxQueryCodePoints());
  }

  @Test
  void maximumLiteralRemainsCompleteInBoundedSnippet() {
    String term = "上限".repeat(128);
    long doc = upload("最长查询", "前".repeat(120) + term + "后".repeat(200));
    publish(doc);
    var result = exact("search_reader", term);
    assertEquals(1, result.total());
    String snippet = result.items().getFirst().snippet();
    assertTrue(snippet.contains(term));
    assertTrue(snippet.codePointCount(0, snippet.length()) <= 318);
    assertTrue(result.items().getFirst().bodyMatch());
  }

  @Test
  void unicodeCaseExpansionBeforeMatchDoesNotShiftExcerpt() {
    long doc = upload("Unicode定位", "İ".repeat(300) + "唯一定位关键词" + "后".repeat(400));
    publish(doc);
    var item = exact("search_reader", "唯一定位关键词").items().getFirst();
    assertTrue(item.snippet().contains("唯一定位关键词"));
    assertTrue(item.snippet().startsWith("…"));
    assertTrue(item.snippet().codePointCount(0, item.snippet().length()) <= 240);
  }

  @Test
  void supplementaryMaximumLiteralHasNoSplitSurrogates() {
    String term = "😀".repeat(256);
    long doc = upload("补充平面", "🪴".repeat(200) + term + "🌻".repeat(300));
    publish(doc);
    String snippet = exact("search_reader", term).items().getFirst().snippet();
    assertTrue(snippet.contains(term));
    assertTrue(snippet.codePointCount(0, snippet.length()) <= 318);
    for (int i = 0; i < snippet.length(); i++) {
      char c = snippet.charAt(i);
      if (Character.isHighSurrogate(c))
        assertTrue(++i < snippet.length() && Character.isLowSurrogate(snippet.charAt(i)));
      else assertFalse(Character.isLowSurrogate(c));
    }
  }

  @Test
  void titleOnlyAndBodyOnlyMatchesDescribeTheActualMatch() {
    long title = upload("仅标题桔梗计划", "没有相关词的正文");
    publish(title);
    var titleHit = exact("search_reader", "桔梗计划").items().getFirst();
    assertFalse(titleHit.bodyMatch());
    assertTrue(titleHit.snippet().contains("桔梗计划"));
    long body = upload("一般制度名称", "正文的桔梗计划说明");
    publish(body);
    var hits = exact("search_reader", "桔梗计划");
    assertEquals(2, hits.total());
    assertTrue(
        hits.items().stream().filter(i -> i.id() == body).findFirst().orElseThrow().bodyMatch());
  }

  @Test
  void scriptAndSqlPayloadsRemainLiteralAuthorizedText() {
    String sql = "' OR 1=1 --", html = "<script>window.__searchInjected=true</script>";
    long doc = upload("安全文本", sql + " " + html);
    publish(doc);
    for (String literal : List.of(sql, html)) {
      var result = exact("search_reader", literal);
      assertEquals(1, result.total());
      assertTrue(result.items().getFirst().snippet().contains(literal));
      assertEquals(0, exact("search_outsider", literal).total());
    }
    assertEquals(1, find("search_reader", "安全文本").total());
  }

  @Test
  void pageBeyondIntegerMultiplicationAndMaximumQueryAreBounded() {
    assertDoesNotThrow(
        () ->
            search.search(
                "search_reader",
                "上限".repeat(128),
                library,
                null,
                null,
                Integer.MAX_VALUE,
                50,
                "exact"));
    assertEquals(0, exact("search_reader", "　 \t\n").total());
    assertEquals(
        400,
        assertThrows(ApiException.class, () -> exact("search_reader", "界".repeat(257))).status);
  }
}
