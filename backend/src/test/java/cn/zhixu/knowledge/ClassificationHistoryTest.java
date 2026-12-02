package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doThrow;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ClassificationService;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.DocumentMetadataHistoryService;
import cn.zhixu.knowledge.content.DocumentMetadataService;
import cn.zhixu.knowledge.content.GovernanceService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** Committed service calls verify classification, history and audit rollback together. */
@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
class ClassificationHistoryTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ClassificationService classification;
  @Autowired DocumentMetadataService metadata;
  @Autowired DocumentMetadataHistoryService history;
  @Autowired GovernanceService governance;
  @MockitoSpyBean AuditService audit;
  long library, document, parent, folder, firstTag, secondTag;
  String owner, editor, reader;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      var url = connection.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Classification checks require disposable database");
    }
    var suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "class_owner_" + suffix;
    editor = "class_editor_" + suffix;
    reader = "class_reader_" + suffix;
    for (var actor : List.of(owner, editor, reader))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role)"
              + " VALUES (?,'unused',?,'USER')",
          actor,
          actor);
    library = content.createLibrary(owner, "分类历史" + suffix, "");
    content.member(owner, library, id(editor), "EDITOR");
    content.member(owner, library, id(reader), "READER");
    document =
        content.upload(
            editor, library, "归类正文.txt", ("分类正文" + suffix).getBytes(StandardCharsets.UTF_8));
    content.transition(editor, document, 0, "submit");
    content.transition(owner, document, 1, "approve");
    parent = classification.folder(owner, library, null, "制度", null, 0);
    folder = classification.folder(owner, library, null, "报销", parent, 0);
    firstTag = classification.tag(owner, library, null, "差旅", 0);
    secondTag = classification.tag(owner, library, null, "财务", 0);
  }

  @AfterEach
  void cleanup() {
    if (library != 0) {
      var scope = " IN (SELECT id FROM knowledge_document WHERE library_id=?)";
      for (var table :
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
      jdbc.update("DELETE FROM library_tag WHERE library_id=?", library);
      jdbc.update("UPDATE library_folder SET parent_id=NULL WHERE library_id=?", library);
      jdbc.update("DELETE FROM library_folder WHERE library_id=?", library);
      jdbc.update("DELETE FROM library_member WHERE library_id=?", library);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", library);
    }
    for (var actor : List.of(owner, editor, reader)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", actor);
      jdbc.update("DELETE FROM app_user WHERE username=?", actor);
    }
  }

  long id(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  long version() {
    return jdbc.queryForObject(
        "SELECT version FROM knowledge_document WHERE id=?", Long.class, document);
  }

  long rows() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM document_metadata_history WHERE document_id=?", Long.class, document);
  }

  DocumentMetadataHistoryService.Page page() {
    return history.list(owner, document, 0, 50);
  }

  void organize() {
    classification.organize(
        editor, document, folder, List.of(secondTag, firstTag, secondTag), version());
  }

  int failure(Runnable action) {
    return assertThrows(ApiException.class, action::run).status;
  }

  @Test
  void firstOrganizeCapturesRealBaselineAndSortedUniqueTagsWithoutChangingOriginal() {
    var original = content.read(owner, document);
    organize();
    var entries = page().items();
    assertEquals(2, entries.size());
    var saved = entries.getFirst();
    assertEquals("CLASSIFICATION_SAVED", saved.kind());
    assertEquals(editor, saved.actorName());
    assertEquals("CLASSIFICATION_BASELINE", entries.get(1).kind());
    assertNull(entries.get(1).before());
    assertNull(entries.get(1).actorName());
    assertTrue(saved.before().classificationCaptured());
    assertNull(saved.before().folderId());
    assertTrue(saved.before().tags().isEmpty());
    assertEquals(folder, saved.after().folderId());
    assertEquals("制度 / 报销", saved.after().folderPath());
    assertEquals(
        List.of(firstTag, secondTag),
        saved.after().tags().stream()
            .map(DocumentMetadataHistoryService.ClassificationTag::id)
            .toList());
    assertEquals(List.of("folderId", "tags"), saved.changedFields());
    var after = content.read(owner, document);
    assertEquals(original.sha256(), after.sha256());
    assertEquals(original.content(), after.content());
    assertEquals(original.authorId(), after.authorId());
    assertEquals(original.version() + 1, saved.after().documentVersion());
  }

  @Test
  void legacyRowsStayUncapturedAndFirstOrganizeAddsObservedClassificationBaseline() {
    jdbc.update(
        "INSERT INTO"
            + " document_metadata_history(document_id,kind,after_title,after_source,after_attribution,after_document_version)"
            + " SELECT id,'UPGRADE_BASELINE',title,'','',version FROM knowledge_document WHERE"
            + " id=?",
        document);
    var legacy = page().items().getFirst();
    assertFalse(legacy.after().classificationCaptured());
    organize();
    var entries = page().items();
    assertEquals(3, entries.size());
    assertEquals("CLASSIFICATION_BASELINE", entries.get(1).kind());
    assertTrue(entries.get(1).after().classificationCaptured());
    assertEquals(legacy, entries.get(2));
    assertFalse(entries.get(2).after().classificationCaptured());
  }

  @Test
  void priorNewMetadataBaselineAlreadyCapturedClassificationAndIsNotDuplicated() {
    metadata.saveMetadata(editor, document, "标题", "", "", version());
    assertEquals(2, rows());
    assertTrue(page().items().get(1).after().classificationCaptured());
    organize();
    assertEquals(3, rows());
    assertEquals(
        0,
        page().items().stream()
            .filter(item -> item.kind().equals("CLASSIFICATION_BASELINE"))
            .count());
  }

  @Test
  void metadataAndValiditySavesKeepObservedClassificationSnapshots() {
    organize();
    metadata.saveMetadata(editor, document, "后续标题", "", "", version());
    var saved = page().items().getFirst();
    assertEquals(folder, saved.before().folderId());
    assertEquals(saved.before().tags(), saved.after().tags());
    assertEquals("制度 / 报销", saved.after().folderPath());
    assertEquals(List.of("title"), saved.changedFields());
    metadata.saveValidity(
        owner, document, null, Instant.parse("2100-01-01T00:00:00.123456Z"), null, version());
    assertEquals(folder, page().items().getFirst().after().folderId());
    assertTrue(page().items().getFirst().after().classificationCaptured());
  }

  @Test
  void taxonomyRenameAndDeletionDoNotRewriteStoredLabelsOrCreatePerDocumentHistory() {
    organize();
    var observed = page().items().getFirst();
    classification.folder(owner, library, folder, "新报销", parent, 0);
    classification.tag(owner, library, firstTag, "新差旅", 0);
    classification.deleteTag(owner, library, secondTag, 0);
    assertEquals(2, rows());
    assertEquals(observed, page().items().getFirst());
    classification.organize(editor, document, null, List.of(), version());
    classification.deleteFolder(owner, library, folder, 1);
    assertEquals(observed, page().items().get(1));
    assertEquals("制度 / 新报销", page().items().getFirst().before().folderPath());
    assertEquals(
        List.of("新差旅"),
        page().items().getFirst().before().tags().stream()
            .map(DocumentMetadataHistoryService.ClassificationTag::name)
            .toList());
  }

  @Test
  void repeatedSameOrganizationRecordsNoInventedFieldChangesAndNoExtraBaseline() {
    organize();
    long previous = version();
    classification.organize(editor, document, folder, List.of(firstTag, secondTag), previous);
    assertEquals(3, rows());
    assertTrue(page().items().getFirst().changedFields().isEmpty());
    assertEquals(previous + 1, page().items().getFirst().after().documentVersion());
  }

  @Test
  void staleInvalidAndReaderRequestsDoNotChangeClassificationOrHistory() {
    long initial = version();
    assertEquals(
        403, failure(() -> classification.organize(reader, document, folder, List.of(), initial)));
    assertEquals(
        400, failure(() -> classification.organize(editor, document, folder, null, initial)));
    assertEquals(
        404,
        failure(
            () ->
                classification.organize(
                    editor, document, folder, List.of(Long.MAX_VALUE), initial)));
    assertEquals(0, rows());
    organize();
    assertEquals(
        409, failure(() -> classification.organize(editor, document, null, List.of(), initial)));
    assertEquals(folder, classification.organization(owner, document).folderId());
    assertEquals(2, rows());
  }

  @Test
  void auditFailureRollsBackHistoryFolderTagsVersionAndMetadataTouch() {
    var before = metadata.read(owner, document);
    doThrow(new IllegalStateException("Simulated organize audit failure"))
        .when(audit)
        .record(editor, "DOCUMENT_ORGANIZED", "DOCUMENT", document);
    assertThrows(IllegalStateException.class, this::organize);
    assertEquals(0, rows());
    assertEquals(before.version(), version());
    assertEquals(before.updatedAt(), metadata.read(owner, document).updatedAt());
    assertNull(classification.organization(owner, document).folderId());
    assertTrue(classification.organization(owner, document).tagIds().isEmpty());
  }

  @Test
  void archivedUnreadableAndForcedPasswordAccountsCannotOrganizeOrReadHistory() {
    organize();
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", editor);
    assertEquals(403, failure(this::organize));
    jdbc.update("UPDATE app_user SET must_change_password=FALSE WHERE username=?", editor);
    long libraryVersion =
        jdbc.queryForObject(
            "SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
    governance.lifecycle(owner, library, "archive", libraryVersion);
    assertEquals(409, failure(this::organize));
    assertEquals(2, page().total());
    assertEquals(403, failure(() -> history.list(editor, document, 0, 20)));
  }

  @Test
  void sourceAclStillProtectsClassificationLabelsInAllSnapshots() {
    organize();
    governance.access(owner, document, true, List.of(id(editor)), version());
    assertEquals(404, failure(this::page));
    assertEquals(403, failure(() -> history.list(editor, document, 0, 20)));
  }

  @Test
  void storedTagNamesRemainSafeDataAndMalformedSnapshotFailsClosed() {
    var tag = classification.tag(owner, library, null, "<script>安全文本</script>", 0);
    classification.organize(editor, document, folder, List.of(tag), version());
    assertEquals(
        "<script>安全文本</script>", page().items().getFirst().after().tags().getFirst().name());
    jdbc.update(
        "UPDATE document_metadata_history SET after_tags_json='not-json' WHERE document_id=? AND"
            + " kind='CLASSIFICATION_SAVED'",
        document);
    assertEquals(503, failure(this::page));
  }
}
