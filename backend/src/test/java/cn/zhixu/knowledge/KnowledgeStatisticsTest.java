package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.search.FulltextSearchService;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Transactional
class KnowledgeStatisticsTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ContentRepository repository;
  @Autowired KnowledgeStatisticsService statistics;
  @Autowired LibraryPermissionService permissions;
  @Autowired AccountService accounts;
  @Autowired FulltextSearchService search;
  @Autowired cn.zhixu.knowledge.search.PersonalSearchService personalSearch;
  @Autowired ConversationService conversations;
  @Autowired LibraryAccessRequestService access;
  @Autowired MockMvc mvc;
  String owner, reviewer, reader, admin, other;
  long library, foreign, document, readerId;

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      String url = c.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "stat_owner_" + suffix;
    reviewer = "stat_reviewer_" + suffix;
    reader = "stat_reader_" + suffix;
    admin = "stat_admin_" + suffix;
    other = "stat_other_" + suffix;
    for (String name : List.of(owner, reviewer, reader, admin, other))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          name,
          name,
          name.equals(admin) ? "ADMIN" : "USER");
    readerId = id(reader);
    library = content.createLibrary(owner, "统计A库" + suffix, "");
    foreign = content.createLibrary(other, "不应泄露B库" + suffix, "");
    content.member(owner, library, id(reviewer), "REVIEWER");
    content.member(owner, library, readerId, "READER");
    document = published(owner, reviewer, library, "statisticsfixture");
    published(other, admin, foreign, "foreignfixture");
  }

  long id(String name) {
    return accounts.require(name).id();
  }

  long published(String author, String approve, long lib, String title) {
    content.member(author, lib, id(approve), "REVIEWER");
    long doc = content.upload(author, lib, title + ".txt", title.getBytes(StandardCharsets.UTF_8));
    content.transition(author, doc, 0, "submit");
    content.transition(approve, doc, 1, "approve");
    return doc;
  }

  int failure(Runnable r) {
    return assertThrows(ApiException.class, r::run).status;
  }

  KnowledgeStatisticsService.Assets assets() {
    return statistics.assets(owner, library, 30);
  }

  MockHttpSession session() {
    var s = new MockHttpSession();
    s.setAttribute("accountVersion", 0L);
    return s;
  }

  FulltextSearchService.Result webSearch(
      String actor,
      String q,
      Long library,
      Long folder,
      Long tag,
      int page,
      int size,
      String mode) {
    return search.searchTracked(
        actor,
        q,
        library,
        folder,
        tag,
        page,
        size,
        mode,
        FulltextSearchService.Filters.defaults(),
        null);
  }

  @Test
  void statusProcessingAndValidityTotalsReconcileAndExcludeOtherLibrary() {
    long draft = content.upload(owner, library, "草稿.txt", new byte[] {65});
    long pending = content.upload(owner, library, "待审.txt", new byte[] {66});
    content.transition(owner, pending, 0, "submit");
    jdbc.update("UPDATE knowledge_document SET parse_state='FAILED' WHERE id=?", draft);
    var result = assets();
    assertEquals(3, result.documents());
    assertEquals(1, result.published());
    assertEquals(1, result.pending());
    assertEquals(1, result.drafts());
    assertEquals(1, result.failed());
    assertEquals(1, result.effective());
    assertEquals(
        result.documents(), result.processing().values().stream().mapToLong(Long::longValue).sum());
    assertEquals(
        result.documents(), result.validity().values().stream().mapToLong(Long::longValue).sum());
    assertEquals(
        result.recent(),
        result.trend().stream().mapToLong(KnowledgeStatisticsService.Day::documents).sum());
    assertEquals(1, statistics.assets(owner, null, 7).libraries());
  }

  @Test
  void globalManagementDoesNotGrantContentStatistics() {
    assertEquals(404, failure(() -> statistics.assets(admin, library, 30)));
    assertTrue(statistics.libraries(admin, "统计A", Long.MAX_VALUE).items().isEmpty());
  }

  @Test
  void readerHasNeitherLibraryStatisticsNorHiddenDirectoryEntries() {
    assertEquals(404, failure(() -> statistics.assets(reader, library, 30)));
    assertEquals(0, statistics.assets(reader, null, 30).documents());
    assertTrue(statistics.libraries(reader, "", Long.MAX_VALUE).items().isEmpty());
  }

  @Test
  void independentManageAndReadGrantsEnableOnlyCurrentScope() {
    permissions.member(owner, library, readerId, List.of("READ", "MANAGE"));
    assertEquals(1, statistics.assets(reader, library, 30).documents());
    permissions.member(owner, library, readerId, List.of("READ"));
    assertEquals(404, failure(() -> statistics.usage(reader, library, 30)));
  }

  @Test
  void adminExplicitReadStillObservesDocumentVisibility() {
    long draft = content.upload(owner, library, "内部草稿.txt", new byte[] {65});
    permissions.member(owner, library, id(admin), List.of("READ"));
    assertEquals(1, statistics.assets(admin, library, 30).documents());
    assertEquals(1, statistics.assets(admin, library, 30).published());
  }

  @Test
  void restrictedDocumentsAndBytesAreFilteredBeforeAggregation() {
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    assertEquals(0, assets().documents());
    assertEquals(0, assets().bytes());
    jdbc.update("INSERT INTO document_acl(document_id,user_id) VALUES (?,?)", document, id(owner));
    assertEquals(1, assets().documents());
  }

  @Test
  void deletedDocumentsDoNotRemainInCounts() {
    jdbc.update(
        "UPDATE knowledge_document SET deleted_at=CURRENT_TIMESTAMP(6) WHERE id=?", document);
    assertEquals(0, assets().documents());
    assertEquals(0, assets().recent());
  }

  @Test
  void archivedLibrariesRemainExplicitlyLabeled() {
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertEquals(1, assets().documents());
    assertEquals("ARCHIVED", assets().items().getFirst().state());
  }

  @Test
  void temporalBoundariesAreExclusiveAndFailedPublicationIsNotEffective() {
    jdbc.update(
        "UPDATE document_metadata SET expires_at=? WHERE document_id=?",
        Timestamp.from(Instant.now().minusSeconds(1)),
        document);
    assertEquals(1, assets().validity().get("EXPIRED"));
    assertEquals(0, assets().effective());
    jdbc.update(
        "UPDATE document_metadata SET expires_at=NULL,effective_from=? WHERE document_id=?",
        Timestamp.from(Instant.now().plusSeconds(3600)),
        document);
    assertEquals(1, assets().validity().get("FUTURE"));
    jdbc.update("UPDATE knowledge_document SET parse_state='FAILED' WHERE id=?", document);
    assertEquals(1, assets().validity().get("NOT_READY"));
  }

  @Test
  void activeReplacementMovesOldDocumentOutOfEffectiveBucket() {
    long replacement = published(owner, reviewer, library, "replacementfixture");
    jdbc.update(
        "UPDATE document_metadata SET replacement_document_id=? WHERE document_id=?",
        replacement,
        document);
    assertEquals(1, assets().validity().get("SUPERSEDED"));
    assertEquals(1, assets().effective());
  }

  @Test
  void sourcePermissionWithdrawalRemovesDerivedRowsAndBytes() {
    jdbc.update(
        "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        document,
        foreign);
    assertEquals(0, assets().documents());
    content.member(other, foreign, id(owner), "READER");
    assertEquals(1, assets().documents());
    content.revoke(other, foreign, id(owner));
    assertEquals(0, assets().bytes());
  }

  @Test
  void naturalDaysUseShanghaiAndExcludeOlderCreatedDocuments() {
    Instant old = Instant.now().minus(Duration.ofDays(95));
    jdbc.update(
        "UPDATE knowledge_document SET created_at=? WHERE id=?", Timestamp.from(old), document);
    var a = assets();
    assertEquals(1, a.documents());
    assertEquals(0, a.recent());
    assertEquals(30, a.trend().size());
    assertEquals("Asia/Shanghai", a.timezone());
    assertEquals(0, a.from().atZone(ZoneId.of("Asia/Shanghai")).getHour());
  }

  @Test
  void invalidWindowsAndHiddenTargetsAreRejected() {
    for (int days : List.of(-1, 0, 1, 31, 1000))
      assertEquals(400, failure(() -> statistics.assets(owner, library, days)));
    assertEquals(400, failure(() -> statistics.assets(owner, 0L, 7)));
    assertEquals(404, failure(() -> statistics.assets(owner, foreign, 7)));
  }

  @Test
  void searchCollectionExcludesGlobalPaginationAndInternalCredentialSearch() {
    webSearch(owner, "statisticsfixture", library, null, null, 1, 20, "exact");
    webSearch(owner, "noresultsfixture", library, null, null, 1, 20, "exact");
    webSearch(owner, "statisticsfixture", library, null, null, 2, 20, "exact");
    webSearch(owner, "statisticsfixture", null, null, null, 1, 20, "exact");
    search.searchForCredential(
        owner,
        "statisticsfixture",
        library,
        null,
        null,
        1,
        20,
        "exact",
        FulltextSearchService.Filters.defaults(),
        null);
    personalSearch.suggestions(owner, "statisticsfixture", library);
    search.search(owner, "statisticsfixture", library, null, null, 1, 20, "exact");
    var result = statistics.usage(owner, library, 7);
    assertEquals(2, result.searches());
    assertEquals(1, result.zeroResults());
    assertEquals(1, result.dailyActive());
    assertEquals(1, result.weeklyActive());
    assertEquals(1, result.monthlyActive());
    assertEquals(
        2, result.trend().stream().mapToLong(KnowledgeStatisticsService.UsageDay::searches).sum());
  }

  @Test
  void rejectedSearchDoesNotProduceEvent() {
    assertEquals(
        404,
        failure(() -> webSearch(reader, "privatefixture", foreign, null, null, 1, 20, "exact")));
    assertEquals(0, statistics.usage(other, foreign, 7).searches());
  }

  @Test
  void pollingKeyIsScopedToActorAndLibraryAndKeepsFirstSearchOutcome() {
    String key = UUID.randomUUID().toString();
    search.searchTracked(
        owner,
        "statisticsfixture",
        library,
        null,
        null,
        1,
        20,
        "exact",
        FulltextSearchService.Filters.defaults(),
        key);
    search.searchTracked(
        owner,
        "nohit",
        library,
        null,
        null,
        1,
        20,
        "exact",
        FulltextSearchService.Filters.defaults(),
        key.toUpperCase(Locale.ROOT));
    assertEquals(1, statistics.usage(owner, library, 7).searches());
    assertEquals(0, statistics.usage(owner, library, 7).zeroResults());
    search.searchTracked(
        reader,
        "nohit",
        library,
        null,
        null,
        1,
        20,
        "exact",
        FulltextSearchService.Filters.defaults(),
        key);
    assertEquals(2, statistics.usage(owner, library, 7).searches());
  }

  @Test
  void invalidPollingKeysFailBeforeCollectionAndReplaysStillCheckPermission() {
    assertEquals(
        400,
        failure(
            () ->
                search.searchTracked(
                    owner,
                    "q",
                    library,
                    null,
                    null,
                    1,
                    20,
                    "exact",
                    FulltextSearchService.Filters.defaults(),
                    "bad")));
    String key = UUID.randomUUID().toString();
    search.searchTracked(
        reader,
        "q",
        library,
        null,
        null,
        1,
        20,
        "exact",
        FulltextSearchService.Filters.defaults(),
        key);
    content.revoke(owner, library, readerId);
    assertEquals(
        404,
        failure(
            () ->
                search.searchTracked(
                    reader,
                    "q",
                    library,
                    null,
                    null,
                    1,
                    20,
                    "exact",
                    FulltextSearchService.Filters.defaults(),
                    key)));
    assertEquals(1, statistics.usage(owner, library, 7).searches());
  }

  @Test
  void questionReplaysDoNotInflateCountsAndDoNotCountInternalSearch() {
    var c = conversations.create(owner, library, "不展示的私人会话");
    String key = UUID.randomUUID().toString();
    var result = conversations.send(owner, c.id(), 0, key, "statisticsfixture");
    conversations.send(owner, c.id(), 0, key, "statisticsfixture");
    var counts = statistics.usage(owner, library, 30);
    assertEquals(1, counts.questions());
    assertEquals(1, counts.citedQuestions());
    assertEquals(0, counts.searches());
    conversations.delete(owner, c.id());
    assertEquals(0, statistics.usage(owner, library, 30).questions());
  }

  @Test
  void recordedActorIdsAreNeverReturnedAndNoQuestionTextColumnExists() throws Exception {
    webSearch(reader, "private employee input", library, null, null, 1, 20, "exact");
    var result = statistics.usage(owner, library, 7);
    String json =
        new com.fasterxml.jackson.databind.ObjectMapper()
            .findAndRegisterModules()
            .writeValueAsString(result);
    assertFalse(json.contains(reader));
    assertFalse(json.contains("private employee input"));
    assertFalse(json.contains("actorId"));
    assertFalse(json.contains("conversation"));
    var names =
        jdbc
            .queryForList(
                "SELECT column_name FROM information_schema.columns WHERE"
                    + " LOWER(table_name)='usage_metric'",
                String.class)
            .stream()
            .map(String::toLowerCase)
            .toList();
    assertFalse(names.contains("question"));
    assertFalse(names.contains("query"));
    assertFalse(names.contains("answer"));
  }

  @Test
  void disabledAndForcedPasswordAccountsLoseStatistics() {
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    assertEquals(403, failure(this::assets));
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE username=?", owner);
    assertEquals(401, failure(this::assets));
  }

  @Test
  void directoryIsPagedAndSearchEscapesWildcards() {
    for (int i = 0; i < 42; i++) content.createLibrary(owner, "统计目录" + i, "");
    var first = statistics.libraries(owner, "统计目录", Long.MAX_VALUE);
    assertEquals(40, first.items().size());
    assertNotNull(first.nextBefore());
    assertEquals(2, statistics.libraries(owner, "统计目录", first.nextBefore()).items().size());
    assertTrue(statistics.libraries(owner, "%", Long.MAX_VALUE).items().isEmpty());
  }

  @Test
  void noHistoricalSearchesAreInventedAndZeroDenominatorsRemainZero() {
    var u = statistics.usage(owner, library, 90);
    assertEquals(0, u.searches());
    assertEquals(0, u.questions());
    assertNotNull(u.collectionStartedAt());
    assertEquals(90, u.trend().size());
  }

  @Test
  void temporaryAdministratorReadExpiresWithoutExposingStatistics() {
    var entry = access.rotate(owner, library, 0);
    var request = access.submit(admin, entry.code(), List.of("READ"), 1, "资产盘点");
    access.approve(owner, request.id(), 0, List.of("READ"), 1, "限时只读");
    assertEquals(1, statistics.assets(admin, library, 7).documents());
    jdbc.update(
        "UPDATE library_access_request SET expires_at=? WHERE id=?",
        Timestamp.from(Instant.now().minusSeconds(1)),
        request.id());
    assertEquals(404, failure(() -> statistics.assets(admin, library, 7)));
  }

  @Test
  void overallCountsDoNotSilentlyTruncateAtLibraryManagementDirectoryLimit() {
    for (int i = 0; i < 201; i++) content.createLibrary(owner, "汇总范围" + i, "");
    var a = statistics.assets(owner, null, 7);
    assertEquals(202, a.libraries());
    assertEquals(1, a.documents());
  }

  @Test
  void activeAccountsAreDistinctAcrossRequestsAndNaturalDayWindows() {
    webSearch(owner, "first", library, null, null, 1, 20, "exact");
    webSearch(owner, "again", library, null, null, 1, 20, "exact");
    webSearch(reader, "eight days ago", library, null, null, 1, 20, "exact");
    jdbc.update(
        "UPDATE usage_metric SET occurred_at=? WHERE library_id=? AND actor_id=?",
        Timestamp.from(Instant.now().minus(Duration.ofDays(8))),
        library,
        readerId);
    var u = statistics.usage(owner, library, 30);
    assertEquals(1, u.dailyActive());
    assertEquals(1, u.weeklyActive());
    assertEquals(2, u.monthlyActive());
    assertEquals(3, u.searches());
  }

  @Test
  void noCitationRoundIsCountedWithoutClaimingSemanticAnswerQuality() {
    var c = conversations.create(owner, library, "私人问题");
    conversations.send(
        owner, c.id(), 0, UUID.randomUUID().toString(), "zzzzzz_no_matching_evidence");
    var u = statistics.usage(owner, library, 7);
    assertEquals(1, u.questions());
    assertEquals(0, u.citedQuestions());
    assertEquals(0, u.searches());
  }

  @Test
  void httpRequiresAuthenticationAndRejectsUnknownOrDuplicateFilters() throws Exception {
    mvc.perform(get("/api/statistics/assets")).andExpect(status().isUnauthorized());
    mvc.perform(
            get("/api/statistics/assets")
                .with(user(owner))
                .session(session())
                .param("libraryId", "" + library))
        .andExpect(status().isOk())
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
        .andExpect(jsonPath("$.documents").value(1));
    mvc.perform(
            get("/api/statistics/usage")
                .with(user(reader))
                .session(session())
                .param("libraryId", "" + library))
        .andExpect(status().isNotFound());
    mvc.perform(
            get("/api/statistics/assets").with(user(owner)).session(session()).param("userId", "1"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            get("/api/statistics/assets")
                .with(user(owner))
                .session(session())
                .param("days", "7", "30"))
        .andExpect(status().isBadRequest());
  }
}
