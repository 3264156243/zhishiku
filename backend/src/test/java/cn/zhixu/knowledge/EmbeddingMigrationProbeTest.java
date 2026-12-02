package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.model.EmbeddingProfile;
import cn.zhixu.knowledge.model.SiliconFlowEmbedding;
import cn.zhixu.knowledge.search.EmbeddingMigrationProbe;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class EmbeddingMigrationProbeTest extends EmbeddingLibrarySnapshotsTest {
  @Autowired EmbeddingMigrationProbe probes;
  private static final EmbeddingProfile ALTERNATE =
      new EmbeddingProfile("siliconflow", "fixture/alternate-model", 1536);

  private void testTarget() {
    fake();
    doReturn(true).when(embeddings).supportsProbe(ALTERNATE);
    doNothing().when(embeddings).probe(ALTERNATE);
    migrations.save(
        owner, library, 0, ALTERNATE.provider(), ALTERNATE.model(), ALTERNATE.dimensions());
  }

  private int error(org.junit.jupiter.api.function.Executable run) {
    return assertThrows(ApiException.class, run).status;
  }

  @Test
  void legacyProviderDefaultsAndOldApiPreservesExplicitProvider() {
    fake();
    jdbc.update(
        "INSERT INTO embedding_migration_target(library_id,version_no,model,dimensions,created_by)"
            + " VALUES(?,1,?,?,?)",
        library,
        SiliconFlowEmbedding.MODEL,
        1024,
        owner);
    assertEquals(
        SiliconFlowEmbedding.PROFILE, migrations.configuration(owner, library).target().profile());
    var changed =
        migrations.save(owner, library, 1, "future-provider", SiliconFlowEmbedding.MODEL, 1024);
    assertEquals(2, changed.target().version());
    assertEquals("future-provider", changed.target().provider());
    assertEquals(changed, migrations.save(owner, library, 2, SiliconFlowEmbedding.MODEL, 1024));
    assertEquals(
        400, error(() -> migrations.save(owner, library, 2, "https://fixture", "fixture/m", 1024)));
    assertEquals(
        "siliconflow", migrations.history(owner, library, null).items().getLast().provider());
  }

  @Test
  void sameModelAndDimensionsOnAnotherProviderNeverReuseOrPublishTheExistingIndex() {
    fake();
    long doc = document(library, editor, "提供方校验.txt", "提供方测试" + UUID.randomUUID(), true);
    retrieval.index(owner, doc, null);
    var index = retrieval.documentIndex(owner, doc);
    var config =
        migrations.save(owner, library, 0, "future-provider", SiliconFlowEmbedding.MODEL, 1024);
    assertFalse(config.targetProbeAvailable());
    var impact = migrations.preview(owner, library, 1);
    assertEquals(0, impact.keep());
    assertEquals(1, impact.rebuild());
    assertTrue(
        impact.blockers().stream().anyMatch(issue -> issue.code().equals("TARGET_NOT_CONNECTED")));
    assertEquals(409, error(() -> targetJobs.submit(owner, doc, index.documentVersion(), 1)));
    assertFalse(librarySwitch.preview(owner, library, 1).canApply());
    assertEquals(
        config.target().profile(),
        generations.create(owner, doc, index.documentVersion(), 1).profile());
    assertEquals(index, retrieval.documentIndex(owner, doc));
  }

  @Test
  void probesExactApprovedProfileOutsideTransactionAndNeverQueuesOrPublishesAnIndex() {
    testTarget();
    long doc = document(library, editor, "接口核验.txt", "保密正文不会作为核验输入" + UUID.randomUUID(), true);
    retrieval.index(owner, doc, null);
    var before = retrieval.documentIndex(owner, doc);
    clearInvocations(embeddings, audit);
    doAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              verify(audit).record(owner, "EMBEDDING_MIGRATION_PROBE_STARTED", "LIBRARY", library);
              return null;
            })
        .when(embeddings)
        .probe(ALTERNATE);
    var result = probes.check(owner, library, 1);
    assertTrue(result.passed());
    assertEquals(1536, result.dimensions());
    assertEquals("MODEL_CONTRACT_OK", result.code());
    assertTrue(
        migrations.preview(owner, library, 1).blockers().stream()
            .anyMatch(issue -> issue.code().equals("TARGET_PROBE_ONLY")));
    assertEquals(409, error(() -> targetJobs.submit(owner, doc, before.documentVersion(), 1)));
    assertEquals(before, retrieval.documentIndex(owner, doc));
    verify(embeddings, never()).embed(anyList());
    verify(embeddings).probe(ALTERNATE);
    verify(audit).record(owner, "EMBEDDING_MIGRATION_PROBE_PASSED", "LIBRARY", library);
  }

  @Test
  void rejectsUnsupportedAndStaleTargetsBeforeExternalWorkAndReportsOnlyFailureCode() {
    testTarget();
    assertEquals(409, error(() -> probes.check(owner, library, 2)));
    assertEquals(403, error(() -> probes.check(editor, library, 1)));
    verify(embeddings, never()).probe(any());
    doThrow(new SiliconFlowEmbedding.Unavailable()).when(embeddings).probe(ALTERNATE);
    var result = probes.check(owner, library, 1);
    assertFalse(result.passed());
    assertEquals("MODEL_CONTRACT_FAILED", result.code());
    migrations.save(owner, library, 1, "fixture/alternate-model", 768);
    assertEquals(409, error(() -> probes.check(owner, library, 2)));
    verify(embeddings, times(1)).probe(any());
    verify(audit).record(owner, "EMBEDDING_MIGRATION_PROBE_FAILED", "LIBRARY", library);
  }

  @Test
  void targetOrAccountChangeDuringNetworkCheckPreventsPublishingTheResult() {
    testTarget();
    doAnswer(
            call -> {
              migrations.save(owner, library, 1, "fixture/updated-target", 1536);
              return null;
            })
        .when(embeddings)
        .probe(ALTERNATE);
    assertEquals(409, error(() -> probes.check(owner, library, 1)));
    migrations.save(owner, library, 2, ALTERNATE.model(), ALTERNATE.dimensions());
    doAnswer(
            call -> {
              jdbc.update(
                  "UPDATE app_user SET auth_version=auth_version+1 WHERE username=?", owner);
              return null;
            })
        .when(embeddings)
        .probe(ALTERNATE);
    assertEquals(403, error(() -> probes.check(owner, library, 3)));
    verify(audit, never())
        .record(eq(owner), eq("EMBEDDING_MIGRATION_PROBE_PASSED"), anyString(), any());
  }

  @Test
  void probeEndpointRequiresCsrfAndReturnsOnlyPublicModelMetadata() throws Exception {
    testTarget();
    var session = new MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, owner));
    String route = "/api/admin/embedding-index/libraries/" + library + "/migration-target/probe";
    mvc.perform(
            post(route)
                .with(user(owner))
                .session(session)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":1}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(route)
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":1}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.passed").value(true))
        .andExpect(jsonPath("$.provider").value("siliconflow"))
        .andExpect(jsonPath("$.dimensions").value(1536))
        .andExpect(jsonPath("$.vectors").doesNotExist())
        .andExpect(jsonPath("$.apiKey").doesNotExist())
        .andExpect(jsonPath("$.endpoint").doesNotExist());
  }
}
