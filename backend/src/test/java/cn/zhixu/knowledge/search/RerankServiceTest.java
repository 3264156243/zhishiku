package cn.zhixu.knowledge.search;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.ObjectProvider;

class RerankServiceTest {
  ObjectProvider<RerankProvider> providers;
  RerankProvider provider;
  RerankService service;
  List<FulltextSearchService.Item> items;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setup() {
    providers = mock(ObjectProvider.class);
    provider = mock(RerankProvider.class);
    when(providers.getIfAvailable()).thenReturn(provider);
    when(provider.identity()).thenReturn("offline-v1");
    when(provider.approvedLibraries()).thenReturn(Set.of(1L));
    service = new RerankService(providers);
    items = List.of(item(1, "甲"), item(2, "乙"));
  }

  @AfterEach
  void close() {
    service.close();
  }

  FulltextSearchService.Item item(long id, String quote) {
    return new FulltextSearchService.Item(
        id,
        1,
        1,
        "标题",
        "a.txt",
        "PUBLISHED",
        2,
        10,
        "READY",
        quote,
        1,
        Instant.EPOCH,
        "作者",
        "txt",
        "ACTIVE",
        null,
        true);
  }

  RerankService.Plan plan() {
    return service.prepare(true, "问题", List.of(1L), items, items.size(), "hybrid", "relevance");
  }

  @Test
  void absentAdapterAndDisabledSwitchNeverExecuteProvider() {
    assertEquals(
        "DISABLED",
        service
            .execute(service.prepare(false, "问题", List.of(1L), items, 2, "hybrid", "relevance"))
            .info()
            .reason());
    when(providers.getIfAvailable()).thenReturn(null);
    assertEquals("NOT_CONFIGURED", service.execute(plan()).info().reason());
    verify(provider, never()).score(any());
  }

  @Test
  void limitsAndApprovalsCannotPartiallyRerank() {
    assertEquals(
        "CANDIDATE_LIMIT",
        service
            .execute(service.prepare(true, "问题", List.of(1L), items, 51, "hybrid", "relevance"))
            .info()
            .reason());
    assertEquals(
        "SORT_OVERRIDE",
        service
            .execute(service.prepare(true, "问题", List.of(1L), items, 2, "semantic", "updated-desc"))
            .info()
            .reason());
    assertEquals(
        "BASELINE_FALLBACK",
        service
            .execute(service.prepare(true, "问题", List.of(1L), items, 2, "fulltext", "relevance"))
            .info()
            .reason());
    when(provider.approvedLibraries()).thenReturn(Set.of());
    assertEquals("SCOPE_NOT_APPROVED", service.execute(plan()).info().reason());
    verify(provider, never()).score(any());
  }

  @Test
  void badModelFingerprintIndicesCountsAndScoresRejectTheWholeResponse() {
    var p = plan();
    var valid = List.of(new RerankProvider.Rank(0, .2), new RerankProvider.Rank(1, .9));
    var bad = new ArrayList<RerankProvider.Response>();
    bad.add(null);
    bad.add(new RerankProvider.Response("other", p.fingerprint(), valid));
    bad.add(new RerankProvider.Response(p.identity(), "other", valid));
    bad.add(new RerankProvider.Response(p.identity(), p.fingerprint(), null));
    for (var rows :
        List.of(
            List.of(new RerankProvider.Rank(0, .2)),
            List.of(new RerankProvider.Rank(0, .2), new RerankProvider.Rank(0, .9)),
            List.of(new RerankProvider.Rank(0, .2), new RerankProvider.Rank(2, .9)),
            List.of(new RerankProvider.Rank(0, .2), new RerankProvider.Rank(1, Double.NaN)),
            List.of(
                new RerankProvider.Rank(0, .2),
                new RerankProvider.Rank(1, Double.POSITIVE_INFINITY)),
            List.of(new RerankProvider.Rank(null, .2), new RerankProvider.Rank(1, .9)),
            List.of(new RerankProvider.Rank(0, null), new RerankProvider.Rank(1, .9))))
      bad.add(new RerankProvider.Response(p.identity(), p.fingerprint(), rows));
    for (var response : bad) {
      var r = RerankService.validate(p, response);
      assertFalse(r.info().applied());
      assertEquals("MALFORMED_RESPONSE", r.info().reason());
      assertTrue(r.order().isEmpty());
    }
  }

  @Test
  void rankTiesKeepBaselineOrderAndReturnedRowOrderIsNotTrusted() {
    var p = plan();
    var response =
        new RerankProvider.Response(
            p.identity(),
            p.fingerprint(),
            List.of(new RerankProvider.Rank(1, .5), new RerankProvider.Rank(0, .5)));
    assertEquals(List.of(0, 1), RerankService.validate(p, response).order());
  }

  @Test
  void transmittedTextIsBoundedWithoutSplittingSupplementaryCharacters() {
    items = List.of(item(1, "😀".repeat(400)));
    var p = plan();
    String text = p.request().documents().getFirst();
    assertEquals(320, text.codePointCount(0, text.length()));
    assertTrue(text.endsWith("…"));
    assertEquals(1, p.request().documents().size());
  }

  @Test
  void providerFailureDoesNotReturnPartialScores() {
    when(provider.score(any())).thenThrow(new IllegalStateException("fixture failure"));
    var d = service.execute(plan());
    assertTrue(d.info().attempted());
    assertFalse(d.info().applied());
    assertEquals("MODEL_UNAVAILABLE", d.info().reason());
    assertTrue(d.order().isEmpty());
  }

  @Test
  void eightSecondDeadlineCancelsAnUnfinishedProvider() {
    var cancelled = new CountDownLatch(1);
    when(provider.score(any()))
        .thenAnswer(
            c -> {
              try {
                new CountDownLatch(1).await();
                return null;
              } catch (InterruptedException stopped) {
                cancelled.countDown();
                throw stopped;
              }
            });
    assertEquals("TIMEOUT", service.execute(plan()).info().reason());
    assertDoesNotThrow(() -> assertTrue(cancelled.await(2, TimeUnit.SECONDS)));
  }

  @Test
  void executorHasTwoSlotsAndNoUnboundedWaitingQueue() throws Exception {
    var entered = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    when(provider.score(any()))
        .thenAnswer(
            c -> {
              entered.countDown();
              assertTrue(release.await(5, TimeUnit.SECONDS));
              RerankProvider.Request r = c.getArgument(0);
              return new RerankProvider.Response(
                  r.identity(),
                  r.candidateFingerprint(),
                  List.of(new RerankProvider.Rank(0, .1), new RerankProvider.Rank(1, .9)));
            });
    try (var pool = Executors.newFixedThreadPool(2)) {
      var a = pool.submit(() -> service.execute(plan()));
      var b = pool.submit(() -> service.execute(plan()));
      assertTrue(entered.await(3, TimeUnit.SECONDS));
      assertEquals("BUSY", service.execute(plan()).info().reason());
      release.countDown();
      assertTrue(a.get(5, TimeUnit.SECONDS).info().applied());
      assertTrue(b.get(5, TimeUnit.SECONDS).info().applied());
    }
  }
}
