package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.DocumentMetadataHistoryService;
import cn.zhixu.knowledge.content.DocumentMetadataService;
import cn.zhixu.knowledge.content.GovernanceService;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Real committed service transactions so failures can be checked after rollback. */
@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(MetadataHistoryTest.FixedTime.class)
class MetadataHistoryTest {
  static final Instant NOW = Instant.parse("2026-11-14T10:00:00.123456Z");

  @TestConfiguration
  static class FixedTime {
    @Bean
    @Primary
    Clock historyTestClock() {
      return Clock.fixed(NOW, ZoneOffset.UTC);
    }
  }

  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired DocumentMetadataService metadata;
  @Autowired DocumentMetadataHistoryService history;
  @Autowired GovernanceService governance;
  @Autowired PlatformTransactionManager transactions;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  long library, document;
  String owner, editor, reader, outsider;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("History checks require dedicated disposable database");
    }
    String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "hist_owner_" + suffix;
    editor = "hist_editor_" + suffix;
    reader = "hist_reader_" + suffix;
    outsider = "hist_outside_" + suffix;
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              for (String name : List.of(owner, editor, reader, outsider))
                jdbc.update(
                    "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
                        + " (?,'unused',?,'USER')",
                    name,
                    name);
              library = content.createLibrary(owner, "元数据历史" + suffix, "");
              content.member(owner, library, id(editor), "EDITOR");
              content.member(owner, library, id(reader), "READER");
              document = document("历史原文");
            });
  }

  @AfterEach
  void cleanup() {
    if (library != 0) {
      String scope = " IN (SELECT id FROM knowledge_document WHERE library_id=?)";
      for (String table :
          List.of(
              "document_metadata_history",
              "governance_todo_acknowledgement",
              "document_metadata",
              "document_search_chunk",
              "document_tag",
              "document_text_chunk",
              "revision_text_chunk",
              "document_revision",
              "document_acl",
              "document_task"))
        jdbc.update("DELETE FROM " + table + " WHERE document_id" + scope, library);
      jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", library);
      jdbc.update("DELETE FROM library_member WHERE library_id=?", library);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", library);
    }
    for (String name : List.of(owner, editor, reader, outsider)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", name);
      jdbc.update("DELETE FROM app_user WHERE username=?", name);
    }
  }

  long id(String name) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
  }

  @Test
  void securityLabelSaveCapturesUnclassifiedBaselineAndPreservesSourceIdentity() {
    var original = content.read(owner, document);
    assertNull(metadata.read(editor, document).securityLevel());
    metadata.saveMetadataV2(
        editor, document, "新的资料标题", "来源说明", "署名", version(document), "SENSITIVE");
    var current = metadata.read(reader, document);
    assertEquals("SENSITIVE", current.securityLevel());
    var entry = history.list(owner, document, 0, 10).items().getFirst();
    assertTrue(entry.before().securityLevelCaptured());
    assertNull(entry.before().securityLevel());
    assertEquals("SENSITIVE", entry.after().securityLevel());
    assertTrue(entry.changedFields().contains("securityLevel"));
    var after = content.read(owner, document);
    assertEquals(original.sha256(), after.sha256());
    assertEquals(original.content(), after.content());
    assertEquals(original.authorId(), after.authorId());
    assertEquals(original.contentRevision(), after.contentRevision());
  }

  @Test
  void legacyWritesAndValidityUpdatesPreserveTheCurrentLabel() {
    metadata.saveMetadataV2(editor, document, "资料", "原来源", "", version(document), "CONFIDENTIAL");
    metadata.saveMetadata(editor, document, "旧客户端更新标题", "新来源", "", version(document));
    metadata.saveValidity(
        owner, document, NOW.minusSeconds(1), NOW.plusSeconds(1), null, version(document));
    assertEquals("CONFIDENTIAL", metadata.read(reader, document).securityLevel());
    assertFalse(
        history
            .list(owner, document, 0, 10)
            .items()
            .getFirst()
            .changedFields()
            .contains("securityLevel"));
  }

  @Test
  void missingUnknownAndWhitespaceLabelsAreRejectedWithoutPartialUpdates() {
    long version = version(document);
    for (String label :
        java.util.Arrays.asList(null, "", "internal", " INTERNAL ", "PUBLIC", "<script>")) {
      assertEquals(
          400,
          failure(() -> metadata.saveMetadataV2(editor, document, "不得写入", "", "", version, label)));
      assertEquals(version, version(document));
      assertEquals(0, rows());
      assertNull(metadata.read(owner, document).securityLevel());
    }
  }

  @Test
  void staleSecuritySaveDoesNotReplaceTheWinnerOrAppendHistory() {
    long old = version(document);
    metadata.saveMetadataV2(editor, document, "先保存", "", "", old, "INTERNAL");
    assertEquals(
        409,
        failure(
            () -> metadata.saveMetadataV2(editor, document, "后保存", "", "", old, "CONFIDENTIAL")));
    assertEquals("INTERNAL", metadata.read(owner, document).securityLevel());
    assertEquals(2, rows());
  }

  @Test
  void labelsNeverGrantReadOrWriteRightsAndOldHistoryRemainsUnknown() {
    metadata.saveMetadataV2(editor, document, "资料", "", "", version(document), "INTERNAL");
    assertEquals(
        403,
        failure(
            () ->
                metadata.saveMetadataV2(
                    reader, document, "资料", "", "", version(document), "CONFIDENTIAL")));
    assertEquals(404, failure(() -> metadata.read(outsider, document)));
    jdbc.update(
        "UPDATE document_metadata_history SET"
            + " before_security_level_captured=FALSE,after_security_level_captured=FALSE,before_security_level=NULL,after_security_level=NULL"
            + " WHERE document_id=?",
        document);
    var old = history.list(owner, document, 0, 10).items().getFirst();
    assertFalse(old.after().securityLevelCaptured());
    metadata.saveMetadataV2(editor, document, "资料", "", "", version(document), "CONFIDENTIAL");
    var fresh = history.list(owner, document, 0, 10).items().getFirst();
    assertTrue(fresh.before().securityLevelCaptured());
    assertEquals("INTERNAL", fresh.before().securityLevel());
    assertFalse(
        history.list(owner, document, 0, 10).items().get(1).after().securityLevelCaptured());
    long savedVersion = version(document);
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    assertEquals(404, failure(() -> metadata.read(owner, document)));
    assertEquals(
        404,
        failure(
            () ->
                metadata.saveMetadataV2(
                    editor, document, "资料", "", "", savedVersion, "INTERNAL")));
  }

  @Test
  void securityAuditFailureRollsBackLabelFieldsVersionHistoryAndSearch() {
    long version = version(document);
    doThrow(new IllegalStateException("synthetic audit failure"))
        .when(audit)
        .record(editor, "DOCUMENT_METADATA_SAVED", "DOCUMENT", document);
    assertThrows(
        IllegalStateException.class,
        () ->
            metadata.saveMetadataV2(editor, document, "不得保留的新标题", "新来源", "", version, "SENSITIVE"));
    assertEquals(version, version(document));
    assertEquals(0, rows());
    assertNull(metadata.read(owner, document).securityLevel());
    assertNotEquals("不得保留的新标题", content.read(owner, document).title());
  }

  @Test
  void v2EndpointRequiresExplicitVersionSessionCsrfAndSupportedLabel() throws Exception {
    String url = "/api/documents/" + document + "/metadata/v2";
    mvc.perform(put(url).contentType("application/json").content("{}"))
        .andExpect(status().isForbidden());
    mvc.perform(put(url).with(user(editor)).contentType("application/json").content("{}"))
        .andExpect(status().isForbidden());
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", jdbc.queryForObject(
        "SELECT auth_version FROM app_user WHERE username=?", Long.class, editor));
    mvc.perform(
            put(url)
                .with(user(editor))
                .with(csrf())
                .session(session)
                .contentType("application/json")
                .content("{\"title\":\"资料\",\"securityLevel\":\"INTERNAL\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            put(url)
                .with(user(editor))
                .with(csrf())
                .session(session)
                .contentType("application/json")
                .content("{\"title\":\"资料\",\"version\":" + version(document) + "}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            put(url)
                .with(user(editor))
                .with(csrf())
                .session(session)
                .contentType("application/json")
                .content(
                    "{\"title\":\"资料\",\"securityLevel\":\"INTERNAL\",\"version\":"
                        + version(document)
                        + "}"))
        .andExpect(status().isOk());
    assertEquals("INTERNAL", metadata.read(reader, document).securityLevel());
  }

  long document(String name) {
    long value =
        content.upload(
            editor,
            library,
            name + ".txt",
            (name + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
    content.transition(editor, value, 0, "submit");
    content.transition(owner, value, 1, "approve");
    return value;
  }

  long version(long value) {
    return jdbc.queryForObject(
        "SELECT version FROM knowledge_document WHERE id=?", Long.class, value);
  }

  long rows() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM document_metadata_history WHERE document_id=?", Long.class, document);
  }

  int failure(Runnable operation) {
    return assertThrows(ApiException.class, operation::run).status;
  }

  void save(String title) {
    metadata.saveMetadata(editor, document, title, "资料室", "业务署名", version(document));
  }

  DocumentMetadataHistoryService.Page page() {
    return history.list(owner, document, 0, 20);
  }

  @Test
  void firstSaveCapturesObservedInitialBaselineAndBeforeAfterAtomically() {
    var original = metadata.read(owner, document);
    assertEquals(0, rows());
    assertEquals(0, page().total());
    save("新标题");
    var list = page();
    assertEquals(2, list.total());
    var changed = list.items().get(0);
    var baseline = list.items().get(1);
    assertEquals("INITIAL_BASELINE", baseline.kind());
    assertNull(baseline.actorName());
    assertNull(baseline.before());
    assertEquals(NOW, baseline.recordedAt());
    assertEquals(original.title(), baseline.after().title());
    assertEquals(original.version(), baseline.after().documentVersion());
    assertEquals("METADATA_SAVED", changed.kind());
    assertEquals(editor, changed.actorName());
    assertEquals(original.title(), changed.before().title());
    assertEquals("新标题", changed.after().title());
    assertEquals(List.of("title", "source", "attribution"), changed.changedFields());
    assertEquals(original.version() + 1, changed.after().documentVersion());
  }

  @Test
  void validitySnapshotPreservesMicrosecondsAndFarFutureDates() {
    Instant from = Instant.parse("2100-01-01T00:00:00.123456Z"),
        until = Instant.parse("2101-01-01T00:00:00.654321Z");
    metadata.saveValidity(owner, document, from, until, null, version(document));
    var changed = page().items().getFirst();
    assertEquals("VALIDITY_SAVED", changed.kind());
    assertNull(changed.before().effectiveFrom());
    assertEquals(from, changed.after().effectiveFrom());
    assertEquals(until, changed.after().expiresAt());
    assertEquals(List.of("effectiveFrom", "expiresAt"), changed.changedFields());
  }

  @Test
  void unchangedSaveStillRecordsVersionAdvanceWithoutInventedFieldChanges() {
    save("相同标题");
    long before = version(document);
    save("相同标题");
    var changed = page().items().getFirst();
    assertTrue(changed.changedFields().isEmpty());
    assertEquals(before, changed.before().documentVersion());
    assertEquals(before + 1, changed.after().documentVersion());
    assertEquals(3, rows());
  }

  @Test
  void onlyCurrentOwnerWithReadPermissionCanViewAndAdminHasNoBypass() {
    save("权限历史");
    assertTrue(metadata.read(owner, document).canViewHistory());
    assertFalse(metadata.read(editor, document).canViewHistory());
    assertFalse(metadata.read(reader, document).canViewHistory());
    assertEquals(403, failure(() -> history.list(editor, document, 0, 20)));
    assertEquals(403, failure(() -> history.list(reader, document, 0, 20)));
    jdbc.update("UPDATE app_user SET system_role='ADMIN' WHERE username=?", outsider);
    assertEquals(404, failure(() -> history.list(outsider, document, 0, 20)));
    governance.access(owner, document, true, List.of(id(editor)), version(document));
    assertEquals(404, failure(() -> page()));
  }

  @Test
  void transferRemovesOldOwnerAndGrantsNewOwnerHistory() {
    save("交接历史");
    long revision =
        jdbc.queryForObject(
            "SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
    governance.transferOwner(owner, library, id(editor), revision);
    assertFalse(metadata.read(owner, document).canViewHistory());
    assertEquals(403, failure(() -> page()));
    assertEquals(2, history.list(editor, document, 0, 20).total());
  }

  @Test
  void archivedLibraryCanReadHistoryButCannotWriteNewSnapshot() {
    save("归档历史");
    long revision =
        jdbc.queryForObject(
            "SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
    governance.lifecycle(owner, library, "archive", revision);
    assertTrue(metadata.read(owner, document).canViewHistory());
    assertFalse(metadata.read(owner, document).canManageValidity());
    assertEquals(2, page().total());
    assertEquals(409, failure(() -> save("不能写")));
    assertEquals(2, rows());
  }

  @Test
  void historicalReplacementIdsAndCaptionsAreDynamicallyRedactedInBothSnapshots() {
    long target = document("替代目标");
    metadata.saveValidity(owner, document, null, null, target, version(document));
    save("保留替代");
    metadata.saveMetadata(editor, target, "目标当前标题", "", "", version(target));
    assertEquals("目标当前标题", page().items().getFirst().before().replacementTitle());
    governance.access(owner, target, true, List.of(id(editor)), version(target));
    var changed = page().items().getFirst();
    assertTrue(changed.before().replacementRestricted());
    assertTrue(changed.after().replacementRestricted());
    assertNull(changed.before().replacementDocumentId());
    assertNull(changed.before().replacementTitle());
    assertNull(changed.after().replacementDocumentId());
    assertNull(changed.after().replacementTitle());
    governance.access(owner, target, false, List.of(), version(target));
    assertEquals(target, page().items().getFirst().after().replacementDocumentId());
  }

  @Test
  void recycledHistoricalTargetIsHiddenWithoutDeletingRecordedRelation() {
    long target = document("回收目标");
    metadata.saveValidity(owner, document, null, null, target, version(document));
    governance.deleteDocument(owner, target, version(target));
    assertTrue(page().items().getFirst().after().replacementRestricted());
    assertEquals(
        target,
        jdbc.queryForObject(
            "SELECT after_replacement_document_id FROM document_metadata_history WHERE"
                + " document_id=? AND kind='VALIDITY_SAVED'",
            Long.class,
            document));
  }

  @Test
  void staleInvalidAndUnauthorizedSavesDoNotAppendHistory() {
    long initial = version(document);
    assertEquals(400, failure(() -> metadata.saveMetadata(editor, document, " ", "", "", initial)));
    assertEquals(
        403, failure(() -> metadata.saveMetadata(reader, document, "无权", "", "", initial)));
    assertEquals(0, rows());
    save("首个修改");
    assertEquals(
        409, failure(() -> metadata.saveMetadata(editor, document, "迟到修改", "", "", initial)));
    assertEquals(2, rows());
  }

  @Test
  void auditFailureRollsBackSnapshotsMetadataVersionAndSearchIndex() {
    var original = metadata.read(owner, document);
    doThrow(new IllegalStateException("Simulated audit failure"))
        .when(audit)
        .record(editor, "DOCUMENT_METADATA_SAVED", "DOCUMENT", document);
    assertThrows(IllegalStateException.class, () -> save("不应提交"));
    assertEquals(0, rows());
    var after = metadata.read(owner, document);
    assertEquals(original.title(), after.title());
    assertEquals(original.version(), after.version());
    assertEquals(original.source(), after.source());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=? AND search_text LIKE"
                + " '%不应提交%'",
            Long.class, document));
  }

  @Test
  void stablePaginationUsesHistoryIdEvenWhenClockTimestampsTie() {
    save("第一修改");
    save("第二修改");
    save("第三修改");
    var a = history.list(owner, document, 0, 1);
    var b = history.list(owner, document, 1, 1);
    assertEquals(4, a.total());
    assertEquals(4, b.total());
    assertTrue(a.items().getFirst().id() > b.items().getFirst().id());
    assertEquals(a.items().getFirst().recordedAt(), b.items().getFirst().recordedAt());
    assertTrue(history.list(owner, document, 4, 1).items().isEmpty());
    assertEquals(400, failure(() -> history.list(owner, document, -1, 20)));
    assertEquals(400, failure(() -> history.list(owner, document, 0, 51)));
  }

  @Test
  void touchIsOutsideExplicitHistoryAndDisabledForcedChangeOrRecycledSourceCannotRead() {
    new TransactionTemplate(transactions).executeWithoutResult(status -> metadata.touch(document));
    assertEquals(0, rows());
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    assertEquals(403, failure(() -> page()));
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE username=?", owner);
    assertEquals(401, failure(() -> page()));
    jdbc.update("UPDATE app_user SET enabled=TRUE WHERE username=?", owner);
    governance.deleteDocument(owner, document, version(document));
    assertEquals(404, failure(() -> page()));
  }

  @Test
  void endpointRequiresLoginAndExposesReadOnlyPagination() throws Exception {
    save("接口历史");
    mvc.perform(get("/api/documents/" + document + "/metadata/history"))
        .andExpect(status().isUnauthorized());
    var session = new MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, owner));
    mvc.perform(
            get("/api/documents/" + document + "/metadata/history?page=0&size=1")
                .with(user(owner))
                .session(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(2))
        .andExpect(jsonPath("$.items[0].kind").value("METADATA_SAVED"));
    mvc.perform(
            delete("/api/documents/" + document + "/metadata/history")
                .with(user(owner))
                .session(session)
                .with(csrf()))
        .andExpect(status().isMethodNotAllowed());
  }
}
