package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import cn.zhixu.knowledge.search.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@SpringBootTest(
    properties = {
      "spring.config.import=",
      "knowledge.bootstrap.password=",
      "knowledge.embedding.test-library-id=1",
      "knowledge.embedding.api-key=fake"
    })
@ActiveProfiles("test")
@AutoConfigureMockMvc
class HybridSearchTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired GovernanceService governance;
  @Autowired DocumentMetadataService metadata;
  @Autowired HybridAnswerRetrieval retrieval;
  @Autowired HybridSearchService search;
  @Autowired MockMvc mvc;
  @Autowired PersonalSearchService personal;
  @MockitoSpyBean SiliconFlowEmbedding embedding;
  @MockitoSpyBean cn.zhixu.knowledge.analytics.UsageMetricRecorder metrics;
  @MockitoBean RerankProvider reranker;
  @Autowired KnowledgeStatisticsService statistics;
  long library, readerId;
  String owner, editor, reader;
  final String QUESTION = "出差怎么报账";

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      var url = c.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Disposable database required");
    }
    var suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "hs_owner_" + suffix;
    editor = "hs_editor_" + suffix;
    reader = "hs_reader_" + suffix;
    for (var a : List.of(owner, editor, reader))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          a,
          a,
          a.equals(owner) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "混合搜索回归", "");
    readerId = id(reader);
    content.member(owner, library, id(editor), "EDITOR");
    content.member(owner, library, readerId, "READER");
    doReturn(List.of(library)).when(embedding).libraries();
    fake();
    when(reranker.identity()).thenReturn("offline-contract-reranker-v1");
    when(reranker.approvedLibraries()).thenAnswer(c -> Set.of(library));
    when(reranker.score(any()))
        .thenAnswer(
            c -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              return rankingResponse(c.getArgument(0));
            });
  }

  RerankProvider.Response rankingResponse(RerankProvider.Request request) {
    var rows = new ArrayList<RerankProvider.Rank>();
    for (int n = 0; n < request.documents().size(); n++)
      rows.add(new RerankProvider.Rank(n, (double) n));
    return new RerankProvider.Response(request.identity(), request.candidateFingerprint(), rows);
  }

  HybridSearchService.Input rerankInput(int page, int size) {
    return new HybridSearchService.Input(
        "差旅",
        List.of(library),
        null,
        null,
        page,
        size,
        "hybrid",
        FulltextSearchService.Filters.defaults(),
        true);
  }

  @Test
  void independentRerankingPreservesTheCompleteAuthorizedCandidateSet() {
    doc("差旅制度甲.txt", "差旅报销流程甲。", true);
    doc("差旅制度乙.txt", "差旅报销流程乙。", true);
    var baseline = query("差旅", "hybrid");
    var result = search.query(reader, rerankInput(1, 20), () -> {});
    assertEquals(
        baseline.items().stream()
            .map(FulltextSearchService.Item::id)
            .collect(java.util.stream.Collectors.toSet()),
        result.items().stream()
            .map(FulltextSearchService.Item::id)
            .collect(java.util.stream.Collectors.toSet()));
    assertEquals(baseline.items().getLast().id(), result.items().getFirst().id());
    assertEquals(baseline.rerank().candidateFingerprint(), result.rerank().candidateFingerprint());
    assertTrue(result.rerank().applied());
    assertTrue(result.rerank().attempted());
  }

  @Test
  void rerankingHappensBeforePaginationAndDoesNotIncreaseSearchCount() {
    doc("差旅制度甲.txt", "差旅报销流程甲。", true);
    doc("差旅制度乙.txt", "差旅报销流程乙。", true);
    String key = UUID.randomUUID().toString();
    var first = search.query(reader, rerankInput(1, 1), () -> {}, key);
    var second = search.query(reader, rerankInput(2, 1), () -> {}, key);
    assertEquals(1, first.items().size());
    assertEquals(1, second.items().size());
    assertNotEquals(first.items().getFirst().id(), second.items().getFirst().id());
    assertEquals(first.rerank().candidateFingerprint(), second.rerank().candidateFingerprint());
    assertEquals(1, searches());
  }

  @Test
  void malformedRerankResponseRestoresWholeOriginalOrder() {
    doc("差旅制度甲.txt", "差旅报销流程甲。", true);
    doc("差旅制度乙.txt", "差旅报销流程乙。", true);
    var baseline = query("差旅", "hybrid");
    doAnswer(
            c -> {
              RerankProvider.Request r = c.getArgument(0);
              return new RerankProvider.Response(
                  r.identity(),
                  r.candidateFingerprint(),
                  List.of(new RerankProvider.Rank(0, 1.0), new RerankProvider.Rank(0, 2.0)));
            })
        .when(reranker)
        .score(any());
    var result = search.query(reader, rerankInput(1, 20), () -> {});
    assertEquals(baseline.items(), result.items());
    assertFalse(result.rerank().applied());
    assertEquals("MALFORMED_RESPONSE", result.rerank().reason());
  }

  @Test
  void changedDocumentDuringRerankingRejectsInsteadOfFallingBack() {
    long d = doc("差旅制度.txt", "差旅报销流程。", true);
    doAnswer(
            c -> {
              metadata.saveMetadata(owner, d, "调整后的标题", "", "", version(d));
              return rankingResponse(c.getArgument(0));
            })
        .when(reranker)
        .score(any());
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> search.query(reader, rerankInput(1, 20), () -> {}))
            .status);
    assertEquals(0, searches());
  }

  @Test
  void revokedLibraryDuringRerankingCannotReturnOldCandidates() {
    doc("差旅制度.txt", "差旅报销流程。", true);
    doAnswer(
            c -> {
              jdbc.update(
                  "DELETE FROM library_member WHERE library_id=? AND user_id=?", library, readerId);
              return rankingResponse(c.getArgument(0));
            })
        .when(reranker)
        .score(any());
    assertEquals(
        404,
        assertThrows(ApiException.class, () -> search.query(reader, rerankInput(1, 20), () -> {}))
            .status);
    assertEquals(0, searches());
  }

  @Test
  void changedIndexGenerationDuringRerankingRejectsOldSnapshot() {
    long d = doc("差旅制度.txt", "差旅报销流程。", true);
    doAnswer(
            c -> {
              jdbc.update(
                  "UPDATE document_embedding_chunk SET build_id=? WHERE document_id=?",
                  UUID.randomUUID().toString(),
                  d);
              return rankingResponse(c.getArgument(0));
            })
        .when(reranker)
        .score(any());
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> search.query(reader, rerankInput(1, 20), () -> {}))
            .status);
  }

  @Test
  void changedRerankApprovalCannotBecomeAKeywordFallback() {
    doc("差旅制度.txt", "差旅报销流程。", true);
    doAnswer(
            c -> {
              when(reranker.approvedLibraries()).thenReturn(Set.of());
              return rankingResponse(c.getArgument(0));
            })
        .when(reranker)
        .score(any());
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> search.query(reader, rerankInput(1, 20), () -> {}))
            .status);
  }

  long id(String a) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, a);
  }

  void fake() {
    doAnswer(
            c ->
                c.<List<String>>getArgument(0).stream()
                    .map(
                        text -> {
                          float[] v = new float[1024];
                          v[text.contains("差旅") || text.contains("出差") ? 0 : 1] = 1;
                          return v;
                        })
                    .toList())
        .when(embedding)
        .embed(anyList());
  }

  long doc(String name, String body, boolean index) {
    long d = content.upload(editor, library, name, body.getBytes(StandardCharsets.UTF_8));
    content.transition(editor, d, 0, "submit");
    content.transition(owner, d, 1, "approve");
    if (index) retrieval.index(owner, d, null);
    return d;
  }

  HybridSearchService.Input input(String q, String method, FulltextSearchService.Filters f) {
    return new HybridSearchService.Input(q, List.of(library), null, null, 1, 20, method, f);
  }

  HybridSearchService.Result query(String q, String method) {
    return search.query(
        reader, input(q, method, FulltextSearchService.Filters.defaults()), () -> {});
  }

  long version(long d) {
    return content.read(owner, d).version();
  }

  @Test
  void synonymSearchReturnsAuthorizedOriginalPassageAndStrategy() {
    long d = doc("员工制度.txt", "差旅报销：返程后填写费用申请并附发票。", true);
    doc("账号安全.txt", "账号密码每九十天更新。", true);
    var r = query(QUESTION, "semantic");
    assertEquals(1, r.total());
    assertEquals(d, r.items().getFirst().id());
    assertTrue(r.items().getFirst().snippet().contains("差旅报销"));
    assertEquals("semantic", r.effectiveMode());
    assertEquals("authorized-search-semantic-rank-v1", r.strategy());
    assertEquals("SEMANTIC", r.matches().get(d));
    assertTrue(r.vectorAttempted());
  }

  @Test
  void hybridFusesRanksAndDeduplicatesActualChannels() {
    long d = doc("制度说明.txt", "差旅报销步骤。", true);
    var r = query("差旅", "hybrid");
    assertEquals(1, r.total());
    assertEquals(d, r.items().getFirst().id());
    assertEquals("BOTH", r.matches().get(d));
    assertEquals("authorized-search-hybrid-rrf-v1", r.strategy());
  }

  @Test
  void modelCallHasNoBusinessTransactionOrLibraryLocks() {
    doc("制度.txt", "差旅报销步骤。", true);
    doAnswer(
            c -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              return List.of(unit());
            })
        .when(embedding)
        .embed(anyList());
    assertEquals(1, query(QUESTION, "semantic").total());
  }

  float[] unit() {
    var v = new float[1024];
    v[0] = 1;
    return v;
  }

  @Test
  void unavailableVectorServiceExplicitlyFallsBackToKeyword() {
    doc("差旅制度.txt", "差旅报销步骤。", true);
    doThrow(new SiliconFlowEmbedding.Unavailable()).when(embedding).embed(anyList());
    var r = query("差旅", "hybrid");
    assertEquals(1, r.total());
    assertEquals("fulltext", r.effectiveMode());
    assertEquals("VECTOR_UNAVAILABLE", r.fallbackReason());
    assertTrue(r.vectorAttempted());
  }

  @Test
  void missingIndexDoesNotSendUserQuestion() {
    doc("差旅制度.txt", "差旅报销步骤。", false);
    clearInvocations(embedding);
    var r = query("差旅", "semantic");
    assertEquals("NO_CURRENT_INDEX", r.fallbackReason());
    assertFalse(r.vectorAttempted());
    verify(embedding, never()).embed(anyList());
  }

  @Test
  void partialOrCorruptIndexNeverPretendsToSearchTheWholeScope() {
    long d = doc("已索引制度.txt", "差旅报销流程甲。", true);
    doc("未索引制度.txt", "差旅报销流程乙。", false);
    clearInvocations(embedding);
    var r = query("差旅", "hybrid");
    assertEquals("PARTIAL_INDEX", r.fallbackReason());
    assertFalse(r.vectorAttempted());
    assertEquals(2, r.total());
    verify(embedding, never()).embed(anyList());
    jdbc.update(
        "UPDATE document_embedding_chunk SET embedding=? WHERE document_id=?", new byte[4096], d);
    assertEquals("PARTIAL_INDEX", query("差旅", "semantic").fallbackReason());
    verify(embedding, never()).embed(anyList());
  }

  long searches() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM usage_metric WHERE actor_id=? AND kind='SEARCH'",
        Long.class,
        readerId);
  }

  @Test
  void explicitSemanticSearchIsRecordedOnceAndVerificationDoesNotCount() {
    long d = doc("差旅制度.txt", "差旅报销流程。", true);
    String key = UUID.randomUUID().toString();
    var in = input(QUESTION, "semantic", FulltextSearchService.Filters.defaults());
    var r = search.query(reader, in, () -> {}, key.toUpperCase(Locale.ROOT));
    search.query(reader, in, () -> {}, key);
    assertEquals(1, searches());
    assertFalse(
        jdbc.queryForObject(
            "SELECT zero_result FROM usage_metric WHERE actor_id=? AND kind='SEARCH'",
            Boolean.class,
            readerId));
    search.verifyPage(reader, r.resolvedLibraries(), Map.of(d, r.items().getFirst().version()));
    assertEquals(1, searches());
    assertEquals(1, statistics.usage(owner, library, 7).searches());
  }

  @Test
  void fallbackZeroResultAndNewIntentAreRecordedWithoutQueryText() {
    doc("差旅制度.txt", "差旅报销流程。", false);
    search.query(
        reader,
        input(QUESTION, "hybrid", FulltextSearchService.Filters.defaults()),
        () -> {},
        UUID.randomUUID().toString());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM usage_metric WHERE actor_id=? AND zero_result=TRUE",
            Long.class,
            readerId));
    search.query(
        reader,
        input("差旅", "hybrid", FulltextSearchService.Filters.defaults()),
        () -> {},
        UUID.randomUUID().toString());
    assertEquals(2, searches());
    var cols =
        jdbc.queryForList("SELECT * FROM usage_metric WHERE actor_id=?", readerId)
            .getFirst()
            .keySet();
    assertFalse(
        cols.stream()
            .anyMatch(
                c ->
                    c.toLowerCase(Locale.ROOT)
                        .matches(".*(query|question|answer|snippet|content).*")));
  }

  @Test
  void laterPagesAndImplicitAllScopeDoNotInflateSingleLibraryUsage() {
    doc("差旅制度.txt", "差旅报销流程。", true);
    String key = UUID.randomUUID().toString();
    var f = FulltextSearchService.Filters.defaults();
    search.query(
        reader,
        new HybridSearchService.Input("差旅", List.of(library), null, null, 2, 20, "hybrid", f),
        () -> {},
        key);
    search.query(
        reader,
        new HybridSearchService.Input("差旅", List.of(), null, null, 1, 20, "hybrid", f),
        () -> {},
        key);
    assertEquals(0, searches());
  }

  @Test
  void invalidStatisticsKeyIsRejectedBeforeModelOrMetric() {
    doc("差旅制度.txt", "差旅报销流程。", true);
    clearInvocations(embedding);
    assertEquals(
        400,
        assertThrows(
                ApiException.class,
                () ->
                    search.query(
                        reader,
                        input(QUESTION, "semantic", FulltextSearchService.Filters.defaults()),
                        () -> {},
                        "not-a-request-id"))
            .status);
    assertEquals(0, searches());
    verify(embedding, never()).embed(anyList());
  }

  @Test
  void metricFailureAfterInsertRollsBackTheMetricTransaction() {
    doc("差旅制度.txt", "差旅报销流程。", false);
    String key = UUID.randomUUID().toString();
    doAnswer(
            c -> {
              c.callRealMethod();
              throw new IllegalStateException("Simulated statistics failure");
            })
        .when(
            org.springframework.test.util.AopTestUtils
                .<cn.zhixu.knowledge.analytics.UsageMetricRecorder>getUltimateTargetObject(metrics))
        .search(readerId, library, false, key);
    assertThrows(
        IllegalStateException.class,
        () ->
            search.query(
                reader,
                input("差旅", "hybrid", FulltextSearchService.Filters.defaults()),
                () -> {},
                key));
    assertEquals(0, searches());
  }

  @Test
  void failedAuthorizationAfterMetricInsertionRollsBackItsCount() {
    doc("差旅制度.txt", "差旅报销流程。", false);
    String key = UUID.randomUUID().toString();
    doAnswer(
            c -> {
              c.callRealMethod();
              jdbc.update("UPDATE app_user SET auth_version=auth_version+1 WHERE id=?", readerId);
              return null;
            })
        .when(
            org.springframework.test.util.AopTestUtils
                .<cn.zhixu.knowledge.analytics.UsageMetricRecorder>getUltimateTargetObject(metrics))
        .search(readerId, library, false, key);
    assertEquals(
        401,
        assertThrows(
                ApiException.class,
                () ->
                    search.query(
                        reader,
                        input("差旅", "hybrid", FulltextSearchService.Filters.defaults()),
                        () -> {},
                        key))
            .status);
    assertEquals(0, searches());
  }

  @Test
  void concurrentSameStatisticsKeyHasOnlyOneEvent() throws Exception {
    doc("差旅制度.txt", "差旅报销流程。", false);
    String key = UUID.randomUUID().toString();
    var ready = new java.util.concurrent.CountDownLatch(2);
    var start = new java.util.concurrent.CountDownLatch(1);
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var tasks = new ArrayList<java.util.concurrent.Future<HybridSearchService.Result>>();
      for (int i = 0; i < 2; i++)
        tasks.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  assertTrue(start.await(10, java.util.concurrent.TimeUnit.SECONDS));
                  return search.query(
                      reader,
                      input("差旅", "hybrid", FulltextSearchService.Filters.defaults()),
                      () -> {},
                      key);
                }));
      assertTrue(ready.await(10, java.util.concurrent.TimeUnit.SECONDS));
      start.countDown();
      for (var t : tasks) assertEquals(1, t.get(20, java.util.concurrent.TimeUnit.SECONDS).total());
    }
    assertEquals(1, searches());
  }

  @Test
  void unapprovedScopeUsesKeywordWithoutExternalRequest() {
    doc("差旅制度.txt", "差旅报销步骤。", true);
    doReturn(List.of()).when(embedding).libraries();
    clearInvocations(embedding);
    var r = query("差旅", "hybrid");
    assertEquals("SCOPE_NOT_APPROVED", r.fallbackReason());
    verify(embedding, never()).embed(anyList());
  }

  @Test
  void unauthorizedRequestedLibraryRejectedBeforeModel() {
    long hidden = content.createLibrary(owner, "私有库", "");
    clearInvocations(embedding);
    var in =
        new HybridSearchService.Input(
            QUESTION,
            List.of(hidden),
            null,
            null,
            1,
            20,
            "semantic",
            FulltextSearchService.Filters.defaults());
    assertEquals(
        404, assertThrows(ApiException.class, () -> search.query(reader, in, () -> {})).status);
    verify(embedding, never()).embed(anyList());
  }

  @Test
  void documentAclFiltersSemanticAndKeywordTotal() {
    long hidden = doc("差旅受限.txt", "差旅报销机密规则。", true);
    long visible = doc("普通制度.txt", "差旅报销公开流程。", true);
    governance.access(owner, hidden, true, List.of(id(owner)), version(hidden));
    var r = query("差旅", "hybrid");
    assertEquals(1, r.total());
    assertEquals(visible, r.items().getFirst().id());
  }

  @Test
  void revocationWhileModelIsRunningRejectsWholeResponse() {
    doc("制度.txt", "差旅报销流程。", true);
    doAnswer(
            c -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              jdbc.update(
                  "DELETE FROM library_member WHERE library_id=? AND user_id=?", library, readerId);
              return List.of(unit());
            })
        .when(embedding)
        .embed(anyList());
    assertEquals(404, assertThrows(ApiException.class, () -> query(QUESTION, "hybrid")).status);
  }

  @Test
  void expiryDuringModelCallRemovesSemanticCandidates() {
    long d = doc("制度.txt", "差旅报销流程。", true);
    doAnswer(
            c -> {
              metadata.saveValidity(
                  owner, d, null, Instant.now().minusSeconds(60), null, version(d));
              return List.of(unit());
            })
        .when(embedding)
        .embed(anyList());
    assertEquals(0, query(QUESTION, "semantic").total());
  }

  @Test
  void accountVersionChangeDuringModelCallRejectsResponse() {
    doc("制度.txt", "差旅报销流程。", true);
    doAnswer(
            c -> {
              jdbc.update("UPDATE app_user SET auth_version=auth_version+1 WHERE id=?", readerId);
              return List.of(unit());
            })
        .when(embedding)
        .embed(anyList());
    assertEquals(401, assertThrows(ApiException.class, () -> query(QUESTION, "semantic")).status);
  }

  @Test
  void fileFiltersApplyBeforeSemanticRanking() {
    doc("文本资料.txt", "差旅报销流程甲。", true);
    long md = doc("说明.md", "差旅报销流程乙。", true);
    var filters = new FulltextSearchService.Filters("md", null, null, null, "relevance", false);
    var r = search.query(reader, input(QUESTION, "semantic", filters), () -> {});
    assertEquals(1, r.total());
    assertEquals(md, r.items().getFirst().id());
  }

  @Test
  void historyModeExplicitlyUsesKeywordAndDoesNotCallVector() {
    doc("差旅制度.txt", "差旅报销流程。", true);
    clearInvocations(embedding);
    var f = new FulltextSearchService.Filters(null, null, null, null, "relevance", true);
    var r = search.query(reader, input("差旅", "semantic", f), () -> {});
    assertEquals("HISTORY_MODE", r.fallbackReason());
    verify(embedding, never()).embed(anyList());
  }

  @Test
  void resultVerificationCatchesVersionAndCurrentValidityChanges() {
    long d = doc("制度.txt", "差旅报销流程。", true);
    var r = query(QUESTION, "semantic");
    var item = r.items().getFirst();
    search.verifyPage(reader, r.resolvedLibraries(), Map.of(d, item.version()));
    metadata.saveValidity(owner, d, null, Instant.now().minusSeconds(1), null, version(d));
    assertEquals(
        409,
        assertThrows(
                ApiException.class,
                () -> search.verifyPage(reader, r.resolvedLibraries(), Map.of(d, item.version())))
            .status);
  }

  @Test
  void invalidQueryAndVerificationBoundsDoNotInvokeModel() {
    clearInvocations(embedding);
    for (String q : List.of("　 ", "界".repeat(257)))
      assertEquals(400, assertThrows(ApiException.class, () -> query(q, "semantic")).status);
    assertEquals(
        400,
        assertThrows(ApiException.class, () -> search.verifyPage(reader, List.of(), Map.of(1L, 0L)))
            .status);
    verify(embedding, never()).embed(anyList());
  }

  @Test
  void semanticHistoryIsOptInForLegacyClientCompatibility() {
    personal.rememberScope(reader, QUESTION, "semantic", List.of(library));
    personal.rememberScope(reader, "差旅", "fulltext", List.of(library));
    assertEquals(1, personal.history(reader).size());
    assertEquals("fulltext", personal.history(reader).getFirst().mode());
    assertEquals(2, personal.history(reader, true).size());
    assertTrue(personal.history(reader, true).stream().anyMatch(h -> h.mode().equals("semantic")));
  }

  @Test
  void historicalFallbackVerificationPreservesExplicitAuthorizedHistory() {
    long d = doc("差旅制度.txt", "差旅报销流程。", true);
    metadata.saveValidity(owner, d, null, Instant.now().minusSeconds(1), null, version(d));
    var f = new FulltextSearchService.Filters(null, null, null, null, "relevance", true);
    var r = search.query(reader, input("差旅", "semantic", f), () -> {});
    assertEquals(1, r.total());
    assertEquals("HISTORY_MODE", r.fallbackReason());
    assertDoesNotThrow(
        () ->
            search.verifyPage(
                reader, r.resolvedLibraries(), Map.of(d, r.items().getFirst().version()), true));
    assertEquals(
        409,
        assertThrows(
                ApiException.class,
                () ->
                    search.verifyPage(
                        reader, r.resolvedLibraries(), Map.of(d, r.items().getFirst().version())))
            .status);
  }

  @Test
  void tooManyAuthorizedDocumentsFallsBackBeforeModel() {
    doc("差旅制度.txt", "差旅报销流程。", true);
    for (int i = 0; i < 200; i++)
      jdbc.update(
          "INSERT INTO"
              + " knowledge_document(library_id,author_id,title,filename,content,original_data,sha256,byte_size,status,parse_state)"
              + " VALUES (?,?,?,'bound.txt','',? ,?,0,'PUBLISHED','READY')",
          library,
          id(editor),
          "候选" + i,
          new byte[0],
          String.format("%064x", i));
    clearInvocations(embedding);
    var r = query("差旅", "hybrid");
    assertEquals("CANDIDATE_LIMIT", r.fallbackReason());
    assertFalse(r.vectorAttempted());
    verify(embedding, never()).embed(anyList());
  }

  MockHttpSession session() {
    var s = new MockHttpSession();
    s.setAttribute(
        "accountVersion",
        jdbc.queryForObject("SELECT auth_version FROM app_user WHERE id=?", Long.class, readerId));
    return s;
  }

  @Test
  void httpRequiresLoginCsrfAndTypedInput() throws Exception {
    String url = "/api/search/retrieval";
    mvc.perform(post(url).contentType("application/json").content("{}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(url)
                .with(user(reader))
                .session(session())
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(url)
                .with(user(reader))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post(url + "/verify")
                .with(user(reader))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content("{\"libraryIds\":[],\"versions\":{}}"))
        .andExpect(status().isNoContent());
  }
}
