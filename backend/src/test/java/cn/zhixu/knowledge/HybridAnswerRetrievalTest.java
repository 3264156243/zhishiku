package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.content.RevisionService;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import cn.zhixu.knowledge.search.HybridAnswerRetrieval;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(
    properties = {
      "spring.config.import=",
      "knowledge.bootstrap.password=",
      "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:hybrid;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;TIME"
          + " ZONE=UTC}",
      "knowledge.embedding.test-library-id=1",
      "knowledge.embedding.api-key=${TEST_EMBEDDING_KEY:fake}"
    })
@ActiveProfiles("test")
class HybridAnswerRetrievalTest {
  private static final String QUESTION = "出差住酒店一晚能报多少？";
  private static final String POLICY = "虚构测试制度：差旅住宿费按城市等级设置报销上限。";
  private static final String UNRELATED = "虚构测试制度：员工应每九十天更改一次公司账号密码。";
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired GovernanceService governance;
  @Autowired RevisionService revisions;
  @Autowired ConversationService conversations;
  @Autowired HybridAnswerRetrieval retrieval;
  @MockitoSpyBean SiliconFlowEmbedding embeddings;
  String owner;
  String editor;
  long library;
  long editorId;

  @BeforeEach
  void fixture() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String address = connection.getMetaData().getURL();
      assertTrue(
          address.startsWith("jdbc:h2:mem:hybrid")
              || address.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"),
          "embedding tests require a dedicated disposable database");
    }
    String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "embed_owner_" + suffix;
    editor = "embed_editor_" + suffix;
    for (String username : List.of(owner, editor)) {
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          username,
          username,
          username.equals(owner) ? "ADMIN" : "USER");
    }
    editorId = jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, editor);
    library = content.createLibrary(owner, "语义检索测试库", "");
    content.member(owner, library, editorId, "EDITOR");
    doReturn(List.of(library)).when(embeddings).libraries();
  }

  protected long document(long target, String actor, String filename, String body, boolean publish) {
    long id = content.upload(actor, target, filename, body.getBytes(StandardCharsets.UTF_8));
    if (publish) {
      long version = content.read(actor, id).version();
      content.transition(actor, id, version, "submit");
      content.transition(owner, id, version + 1, "approve");
    }
    return id;
  }

  private ConversationService.Turn ask(String actor, List<Long> scope, String question) {
    var session = conversations.createScoped(actor, scope, "语义测试");
    return conversations
        .send(actor, session.id(), session.version(), UUID.randomUUID().toString(), question)
        .turns()
        .getFirst();
  }

  protected void fake() {
    doAnswer(
            call ->
                call.<List<String>>getArgument(0).stream()
                    .map(
                        text -> {
                          var vector = new float[SiliconFlowEmbedding.DIMENSIONS];
                          vector[text.contains("差旅") || text.equals(QUESTION) ? 0 : 1] = 1;
                          return vector;
                        })
                    .toList())
        .when(embeddings)
        .embed(anyList());
  }

  @Test
  void citesTheMatchedPassageEvenWithNoSharedKeywords() {
    fake();
    String body = UNRELATED + "无".repeat(240 - UNRELATED.length()) + "\n" + POLICY;
    long target = document(library, editor, "附件.txt", body, true);
    assertTrue(retrieval.index(owner, target, null).indexedChunks() > 1);
    var session = conversations.createScoped(editor, List.of(library), "语义测试");
    var turn =
        conversations
            .send(editor, session.id(), session.version(), UUID.randomUUID().toString(), QUESTION)
            .turns()
            .getFirst();
    assertEquals("authorized-hybrid-v1", turn.strategy());
    assertEquals(target, turn.evidence().getFirst().documentId());
    assertTrue(turn.evidence().getFirst().snippet().contains(POLICY));
    var citation = conversations.citation(editor, session.id(), turn.id(), 0);
    assertTrue(citation.location().start() > 0);
    assertEquals(
        turn.evidence().getFirst().snippet(),
        body.substring(citation.location().start(), citation.location().end()));
  }

  @Test
  void batchesAssistantSubqueriesAndRefusesStaleModelScope() {
    fake();
    long policy = document(library, editor, "制度说明.txt", POLICY, true);
    long unrelated = document(library, editor, "安全说明.txt", UNRELATED, true);
    retrieval.index(owner, policy, null);
    retrieval.index(owner, unrelated, null);
    var scope = List.of(library);
    var queries = List.of(QUESTION, "账号需要定期更新吗");
    var plans = queries.stream()
        .map(query -> retrieval.prepareQuery(editor, query, scope, scope, "fulltext", true))
        .toList();
    clearInvocations(embeddings);
    var vectors = retrieval.executeQueries(plans);
    verify(embeddings, times(1)).embed(queries);
    assertEquals(policy, retrieval.matchesForQuery(editor, plans.getFirst(), vectors.getFirst())
        .getFirst().id());
    assertEquals(unrelated, retrieval.matchesForQuery(editor, plans.getLast(), vectors.getLast())
        .getFirst().id());
    doReturn(List.of()).when(embeddings).libraries();
    clearInvocations(embeddings);
    assertEquals(409,
        assertThrows(ApiException.class, () -> retrieval.executeQueries(plans)).status);
    verify(embeddings, never()).embed(anyList());
  }

  @Test
  void checksAccessAndPilotScopeBeforeExternalCalls() {
    fake();
    long draft = document(library, editor, "草稿.txt", POLICY + "草稿", false);
    long indexed = document(library, editor, "已发布.txt", POLICY, true);
    assertEquals(
        403, assertThrows(ApiException.class, () -> retrieval.index(editor, indexed, null)).status);
    assertEquals(
        404, assertThrows(ApiException.class, () -> retrieval.index(owner, draft, null)).status);
    verify(embeddings, never()).embed(anyList());
    retrieval.index(owner, indexed, null);
    clearInvocations(embeddings);
    long other = content.createLibrary(owner, "非试用库", "");
    content.member(owner, other, editorId, "EDITOR");
    long foreign = document(other, editor, "非试用库资料.txt", POLICY, true);
    assertEquals("authorized-keyword-v1", ask(editor, List.of(), QUESTION).strategy());
    assertEquals(
        404, assertThrows(ApiException.class, () -> retrieval.index(owner, foreign, null)).status);
    assertEquals(
        "authorized-keyword-v1", ask(editor, List.of(library, other), QUESTION).strategy());
    long ownerId =
        jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, owner);
    governance.access(
        owner, indexed, true, List.of(ownerId), governance.access(owner, indexed).version());
    assertTrue(ask(editor, List.of(library), QUESTION).evidence().isEmpty());
    verify(embeddings, never()).embed(anyList());
  }

  @Test
  void mergesApprovedLibrariesAndNeverEmbedsMixedScopes() {
    fake();
    long second = content.createLibrary(owner, "第二试用库", "");
    doReturn(List.of(library, second)).when(embeddings).libraries();
    content.member(owner, second, editorId, "EDITOR");
    long a = document(library, editor, "目录甲.txt", POLICY, true);
    long b = document(second, editor, "目录乙.txt", POLICY + "本条适用于分部。", true);
    retrieval.index(owner, a, null);
    retrieval.index(owner, b, null);
    clearInvocations(embeddings);

    var selected = ask(editor, List.of(library, second), QUESTION);
    assertEquals("authorized-hybrid-v1", selected.strategy());
    assertEquals(List.of(library, second), selected.answerScope().searchedLibraries());
    assertEquals(
        List.of(a, b),
        selected.evidence().stream()
            .map(ConversationService.Evidence::documentId)
            .sorted()
            .toList());
    verify(embeddings, times(1)).embed(List.of(QUESTION));
    assertEquals("authorized-hybrid-v1", ask(editor, List.of(), QUESTION).strategy());
    assertEquals(2, retrieval.status(owner).testLibraries().size());

    long outside = content.createLibrary(owner, "常规资料库", "");
    content.member(owner, outside, editorId, "EDITOR");
    clearInvocations(embeddings);
    assertEquals("authorized-keyword-v1", ask(editor, List.of(), QUESTION).strategy());
    assertEquals(
        "authorized-keyword-v1", ask(editor, List.of(library, outside), QUESTION).strategy());
    var mixed = conversations.createScoped(editor, List.of(library, outside), "范围回退");
    content.revoke(owner, outside, editorId);
    assertEquals(
        "authorized-keyword-v1",
        conversations
            .send(editor, mixed.id(), mixed.version(), UUID.randomUUID().toString(), QUESTION)
            .turns()
            .getFirst()
            .strategy());
    verify(embeddings, never()).embed(anyList());

    content.revoke(owner, second, editorId);
    var narrowed = ask(editor, List.of(), QUESTION);
    assertEquals("authorized-hybrid-v1", narrowed.strategy());
    assertEquals(
        List.of(a),
        narrowed.evidence().stream().map(ConversationService.Evidence::documentId).toList());
  }

  @Test
  void fallsBackOnProviderFailureAndKeepsThePreviousIndex() {
    fake();
    long target = document(library, editor, "差旅.txt", POLICY, true);
    int before = retrieval.index(owner, target, null).indexedChunks();
    doThrow(new SiliconFlowEmbedding.Unavailable()).when(embeddings).embed(anyList());
    assertEquals(
        502, assertThrows(ApiException.class, () -> retrieval.index(owner, target, null)).status);
    assertEquals(
        before,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_embedding_chunk WHERE document_id=?",
            Integer.class,
            target));
    var turn = ask(editor, List.of(library), "差旅");
    assertEquals("authorized-keyword-v1", turn.strategy());
    assertEquals(target, turn.evidence().getFirst().documentId());
  }

  @Test
  void publishedRevisionRequiresExplicitReindexingAndRejectsAnOldConfirmation() {
    fake();
    long target = document(library, editor, "原附件.txt", POLICY, true);
    var missing = retrieval.documentIndex(owner, target);
    assertEquals("MISSING", missing.state());
    retrieval.index(owner, target, change(missing));
    var ready = retrieval.documentIndex(owner, target);
    assertEquals("READY", ready.state());
    assertEquals(ready.contentRevision(), ready.indexedRevision());

    String updated = "虚构制度新版：差旅住宿费上限按新的城市标准执行。";
    long version = content.read(editor, target).version();
    long number =
        revisions.create(
            editor, target, version, "修订附件.txt", updated.getBytes(StandardCharsets.UTF_8), "");
    revisions.transition(editor, target, number, revisionVersion(target, number), "submit");
    revisions.transition(owner, target, number, revisionVersion(target, number), "approve");
    clearInvocations(embeddings);

    var stale = retrieval.documentIndex(owner, target);
    assertEquals("STALE", stale.state());
    assertTrue(stale.eligible());
    assertEquals(ready.indexedRevision(), stale.indexedRevision());
    assertNotEquals(stale.contentRevision(), stale.indexedRevision());
    assertTrue(ask(editor, List.of(library), QUESTION).evidence().isEmpty());
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> retrieval.index(owner, target, change(ready)))
            .status);
    verify(embeddings, never()).embed(anyList());

    retrieval.index(owner, target, change(stale));
    assertEquals("READY", retrieval.documentIndex(owner, target).state());
    var turn = ask(editor, List.of(library), QUESTION);
    assertEquals("authorized-hybrid-v1", turn.strategy());
    assertEquals(updated, turn.evidence().getFirst().snippet());
  }

  @Test
  void removalChecksIndexGenerationAndKeepsTheKeywordDocument() {
    fake();
    long target = document(library, editor, "差旅.txt", POLICY, true);
    retrieval.index(owner, target, null);
    jdbc.update("UPDATE document_embedding_chunk SET build_id=NULL WHERE document_id=?", target);
    var legacy = retrieval.documentIndex(owner, target);
    assertEquals("legacy", legacy.buildId());
    assertEquals("READY", legacy.state());

    retrieval.index(owner, target, change(legacy));
    var rebuilt = retrieval.documentIndex(owner, target);
    assertNotEquals(legacy.buildId(), rebuilt.buildId());
    clearInvocations(embeddings);
    assertEquals(
        409,
        assertThrows(ApiException.class, () -> retrieval.remove(owner, target, change(legacy)))
            .status);
    assertEquals(
        403,
        assertThrows(ApiException.class, () -> retrieval.remove(editor, target, change(rebuilt)))
            .status);
    assertEquals(rebuilt, retrieval.documentIndex(owner, target));

    retrieval.remove(owner, target, change(rebuilt));
    var missing = retrieval.documentIndex(owner, target);
    assertEquals("MISSING", missing.state());
    assertNull(missing.buildId());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE action='DOCUMENT_EMBEDDING_REMOVED' AND"
                + " resource_id=?",
            Integer.class,
            String.valueOf(target)));
    assertTrue(ask(editor, List.of(library), QUESTION).evidence().isEmpty());
    assertEquals(target, ask(editor, List.of(library), "差旅").evidence().getFirst().documentId());
    verify(embeddings, never()).embed(anyList());
  }

  protected long revisionVersion(long document, long number) {
    return revisions.list(owner, document).stream()
        .filter(revision -> revision.number() == number)
        .findFirst()
        .orElseThrow()
        .version();
  }

  protected HybridAnswerRetrieval.IndexChange change(HybridAnswerRetrieval.DocumentIndex index) {
    return new HybridAnswerRetrieval.IndexChange(index.documentVersion(), index.buildId());
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "TEST_EMBEDDING_LIVE", matches = "true")
  void usesTheLiveModelEndToEndForSyntheticDocuments() {
    long expected = document(library, editor, "附件甲.txt", POLICY, true);
    long irrelevant = document(library, editor, "附件乙.txt", UNRELATED, true);
    retrieval.index(owner, expected, null);
    retrieval.index(owner, irrelevant, null);
    var turn = ask(editor, List.of(library), QUESTION);
    assertEquals("authorized-hybrid-v1", turn.strategy());
    assertEquals(
        List.of(expected),
        turn.evidence().stream().map(ConversationService.Evidence::documentId).toList());
    assertEquals(POLICY, turn.evidence().getFirst().snippet());
    assertNotNull(turn.evidence().getFirst().location());
  }
}
