package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.RevisionService;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.notes.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class NoteOrganizationTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired NoteService notes;
  @Autowired NoteAttachmentService attachments;
  @Autowired RevisionService revisions;
  @Autowired NoteOrganizationService groups;
  @Autowired NoteOriginService origins;
  @Autowired ConversationNoteService conversion;
  @Autowired ConversationService conversations;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  String owner, reader, admin;
  long library, document, note;

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      String url = c.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Disposable database only");
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "note_owner_" + suffix;
    reader = "note_reader_" + suffix;
    admin = "note_admin_" + suffix;
    for (String actor : List.of(owner, reader, admin))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          actor,
          actor,
          actor.equals(admin) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "笔记来源库", "");
    content.member(owner, library, uid(reader), "REVIEWER");
    document =
        content.upload(owner, library, "差旅保密制度.txt", "差旅秘密正文".getBytes(StandardCharsets.UTF_8));
    content.transition(owner, document, 0, "submit");
    content.transition(reader, document, 1, "approve");
    note = notes.create(owner, "中文笔记", "正文稀有词");
  }

  long uid(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  int failure(Runnable r) {
    return assertThrows(ApiException.class, r::run).status;
  }

  ConversationService.Detail chat(String actor) {
    long c = conversations.create(actor, library, "转存会话").id();
    return conversations.send(actor, c, 0, UUID.randomUUID().toString(), "差旅");
  }

  NoteService.Note saved(String actor) {
    var d = chat(actor);
    return conversion.save(actor, d.conversation().id(), d.turns().getFirst().id(), 1);
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM knowledge_conversation WHERE library_id=?", library);
    for (String actor : List.of(owner, reader, admin)) {
      jdbc.update(
          "DELETE FROM note_revision WHERE note_id IN (SELECT id FROM personal_note WHERE"
              + " owner_id=?)",
          uid(actor));
      jdbc.update("DELETE FROM personal_note WHERE owner_id=?", uid(actor));
      jdbc.update("DELETE FROM personal_note_group WHERE owner_id=?", uid(actor));
    }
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
      jdbc.update(
          "DELETE FROM "
              + table
              + " WHERE document_id IN (SELECT id FROM knowledge_document WHERE library_id=?)",
          library);
    jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", library);
    jdbc.update("DELETE FROM library_member WHERE library_id=?", library);
    jdbc.update("DELETE FROM knowledge_library WHERE id=?", library);
    for (String actor : List.of(owner, reader, admin)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", actor);
      jdbc.update("DELETE FROM app_user WHERE username=?", actor);
    }
  }

  @Test
  void personalGroupsRejectOtherOwnersAndAdminBypass() {
    var f = groups.create(owner, "FOLDER", "项目");
    assertTrue(groups.groups(admin).isEmpty());
    for (String actor : List.of(reader, admin)) {
      assertEquals(404, failure(() -> groups.rename(actor, f.id(), 0, "窃取")));
      assertEquals(404, failure(() -> groups.delete(actor, f.id(), 0)));
      assertEquals(404, failure(() -> groups.get(actor, note)));
      assertEquals(404, failure(() -> notes.get(actor, note)));
    }
    long otherNote = notes.create(reader, "另一笔记", "");
    assertEquals(404, failure(() -> groups.assign(reader, otherNote, 0, f.id(), List.of())));
    assertEquals(404, failure(() -> notes.search(reader, "", f.id(), null)));
  }

  @Test
  void attachmentPinsTheHistoricalOriginalAndUsesItsOwnMutationVersion() throws IOException {
    var published = content.read(owner, document);
    var added = attachments.add(owner, note, 0, document, published.contentRevision());
    var attachment = added.attachments().getFirst();
    assertEquals(1, added.version());
    assertEquals(added, attachments.add(owner, note, 1, document, published.contentRevision()));
    assertEquals(
        409, failure(() -> attachments.add(owner, note, 0, document, published.contentRevision())));
    assertEquals(0, notes.get(owner, note).version());

    long next =
        revisions.create(
            owner,
            document,
            published.version(),
            "修订资料.txt",
            "新版本资料".getBytes(StandardCharsets.UTF_8),
            "更新");
    assertEquals(404, failure(() -> attachments.add(owner, note, 1, document, next)));
    revisions.transition(owner, document, next, 0, "submit");
    revisions.transition(reader, document, next, 1, "approve");
    assertEquals(next, content.read(owner, document).contentRevision());

    var body = new ByteArrayOutputStream();
    attachments.download(
        owner,
        note,
        attachment.id(),
        (filename, length) -> {
          assertEquals("差旅保密制度.txt", filename);
          return body;
        });
    assertEquals("差旅秘密正文", body.toString(StandardCharsets.UTF_8));
    assertEquals(409, failure(() -> attachments.remove(owner, note, attachment.id(), 0)));
    var removed = attachments.remove(owner, note, attachment.id(), 1);
    assertEquals(2, removed.version());
    assertTrue(removed.attachments().isEmpty());
  }

  @Test
  void namesAreNormalizedAndOptimisticVersionsProtectRenames() {
    var tag = groups.create(owner, "TAG", "  Work ");
    assertEquals("Work", tag.name());
    assertEquals(409, failure(() -> groups.create(owner, "TAG", "work")));
    groups.create(reader, "TAG", "work");
    groups.create(owner, "FOLDER", "work");
    groups.rename(owner, tag.id(), 0, "归档");
    assertEquals(409, failure(() -> groups.rename(owner, tag.id(), 0, "过时")));
    assertEquals(400, failure(() -> groups.create(owner, "UNKNOWN", "类型")));
    assertEquals(400, failure(() -> groups.create(owner, "TAG", "\n")));
    assertEquals(400, failure(() -> groups.create(owner, "TAG", "字".repeat(61))));
  }

  @Test
  void filingAndCombinedSearchPrecedeLimitAndRemainIndependentOfContentVersion() {
    var folder = groups.create(owner, "FOLDER", "工作");
    var tag = groups.create(owner, "TAG", "重点");
    var filed = groups.assign(owner, note, 0, folder.id(), List.of(tag.id()));
    assertEquals(1, filed.version());
    notes.update(owner, note, "中文笔记", "正文稀有词", 0);
    assertEquals(1, groups.get(owner, note).version());
    for (int i = 0; i < 103; i++) notes.create(owner, "普通" + i, "");
    var found = notes.search(owner, "稀有词", folder.id(), tag.id());
    assertEquals(1, found.size());
    assertEquals(note, found.getFirst().id());
    assertEquals(0, notes.search(owner, "稀有词", 0L, null).size());
    assertEquals(409, failure(() -> groups.assign(owner, note, 0, null, List.of())));
    groups.assign(owner, note, 1, null, List.of());
    assertEquals(1, notes.search(owner, "稀有词", 0L, null).size());
    assertEquals(1, notes.get(owner, note).version());
  }

  @Test
  void classificationRejectsWrongKindsDuplicatesAndCrossOwnerAtDatabaseLayer() {
    var f = groups.create(owner, "FOLDER", "目录");
    var t = groups.create(owner, "TAG", "标签");
    var foreign = groups.create(reader, "TAG", "他人标签");
    assertEquals(404, failure(() -> groups.assign(owner, note, 0, t.id(), List.of())));
    assertEquals(404, failure(() -> groups.assign(owner, note, 0, null, List.of(f.id()))));
    assertEquals(400, failure(() -> groups.assign(owner, note, 0, null, List.of(t.id(), t.id()))));
    assertEquals(404, failure(() -> groups.assign(owner, note, 0, null, List.of(foreign.id()))));
    assertThrows(
        org.springframework.dao.DataIntegrityViolationException.class,
        () ->
            jdbc.update(
                "INSERT INTO personal_note_tag(note_id,owner_id,tag_id) VALUES (?,?,?)",
                note,
                uid(owner),
                foreign.id()));
  }

  @Test
  void deleteGroupsRetainsNotesAndInvalidatesOrganizationDrafts() {
    var f = groups.create(owner, "FOLDER", "目录");
    var t = groups.create(owner, "TAG", "标签");
    groups.assign(owner, note, 0, f.id(), List.of(t.id()));
    groups.delete(owner, f.id(), 0);
    assertNull(groups.get(owner, note).folderId());
    assertEquals(2, groups.get(owner, note).version());
    groups.delete(owner, t.id(), 0);
    assertTrue(groups.get(owner, note).tagIds().isEmpty());
    assertEquals(3, groups.get(owner, note).version());
    assertEquals("正文稀有词", notes.get(owner, note).content());
    assertEquals(0, notes.get(owner, note).version());
  }

  @Test
  void quotasAndMaximumTagCountAreServerEnforced() {
    for (int i = 0; i < 100; i++) groups.create(owner, "FOLDER", "目录" + i);
    assertEquals(409, failure(() -> groups.create(owner, "FOLDER", "超限")));
    var tags = new ArrayList<Long>();
    for (int i = 0; i < 11; i++) tags.add(groups.create(owner, "TAG", "标签" + i).id());
    assertEquals(400, failure(() -> groups.assign(owner, note, 0, null, tags)));
    groups.assign(owner, note, 0, null, tags.subList(0, 10));
    assertEquals(10, groups.get(owner, note).tagIds().size());
  }

  @Test
  void filingAndGroupDeletionRollbackWhenAuditFails() {
    var f = groups.create(owner, "FOLDER", "目录");
    doThrow(new IllegalStateException("audit failed"))
        .when(audit)
        .record(owner, "NOTE_ORGANIZATION_UPDATED", "NOTE", note);
    assertThrows(
        IllegalStateException.class, () -> groups.assign(owner, note, 0, f.id(), List.of()));
    assertNull(groups.get(owner, note).folderId());
    assertEquals(0, groups.get(owner, note).version());
    doThrow(new IllegalStateException("audit failed"))
        .when(audit)
        .record(owner, "NOTE_GROUP_REMOVED", "NOTE_GROUP", f.id());
    assertThrows(IllegalStateException.class, () -> groups.delete(owner, f.id(), 0));
    assertEquals(1, groups.groups(owner).size());
  }

  @Test
  void scopedGroundedAnswerCanBeSavedWithActualEngineAndOriginAndRemainsDynamicallyRestricted()
      throws Exception {
    long id = conversations.createScoped(owner, List.of(library), "单库范围真实来源").id();
    var detail = conversations.send(owner, id, 0, UUID.randomUUID().toString(), "差旅");
    long turn = detail.turns().getFirst().id();
    // Saved-answer protocol fixture: no provider call and no model-quality claim.
    jdbc.update(
        "UPDATE conversation_turn SET"
            + " engine='approved-real-contract',prompt_source='BUILTIN',prompt_revision=2,answer='由当前授权制度生成的答案'"
            + " WHERE id=?",
        turn);
    var saved = conversion.save(owner, id, turn, 1);
    assertTrue(saved.content().contains("## AI回答"));
    assertFalse(saved.content().contains("模拟回答"));
    assertEquals("approved-real-contract", origins.detail(owner, saved.id()).engine());
    assertEquals(library, origins.detail(owner, saved.id()).libraryId());
    assertEquals(document, origins.detail(owner, saved.id()).evidence().getFirst().documentId());
    var exported = new ByteArrayOutputStream();
    notes.exportMarkdown(owner, saved.id(), 0, (name, size) -> exported);
    assertTrue(exported.toString(StandardCharsets.UTF_8).contains("AI来源标记：AI生成"));
    assertFalse(exported.toString(StandardCharsets.UTF_8).contains("未接真实模型"));
    assertEquals(saved.id(), conversion.save(owner, id, turn, 1).id());
    jdbc.update(
        "UPDATE knowledge_document SET restricted=TRUE,version=version+1 WHERE id=?", document);
    assertTrue(notes.get(owner, saved.id()).restricted());
    assertEquals("", notes.get(owner, saved.id()).content());
    assertEquals(409, failure(() -> conversion.save(owner, id, turn, 1)));
    assertEquals(
        404,
        assertThrows(
                ApiException.class,
                () ->
                    notes.exportMarkdown(
                        owner, saved.id(), 0, (name, size) -> new ByteArrayOutputStream()))
            .status);
  }

  @Test
  void allAccessibleScopeUsesActualSingleSourceRatherThanScopePlaceholder() {
    long id = conversations.createScoped(owner, List.of(), "全部范围单来源").id();
    var detail = conversations.send(owner, id, 0, UUID.randomUUID().toString(), "差旅");
    var saved = conversion.save(owner, id, detail.turns().getFirst().id(), 1);
    assertEquals(library, origins.detail(owner, saved.id()).libraryId());
    assertFalse(notes.get(owner, saved.id()).restricted());
  }

  @Test
  void ungroundedRealAnswerAndCrossLibraryHistoricalDependencyCannotBeSaved() throws Exception {
    long id = conversations.createScoped(owner, List.of(library), "不支持的来源").id();
    var detail = conversations.send(owner, id, 0, UUID.randomUUID().toString(), "差旅");
    long turn = detail.turns().getFirst().id();
    jdbc.update(
        "UPDATE conversation_turn SET"
            + " engine='approved-real-contract',prompt_source='GENERAL',strategy='assistant-general-v1'"
            + " WHERE id=?",
        turn);
    assertEquals(409, failure(() -> conversion.save(owner, id, turn, 1)));
    long other = content.createLibrary(owner, "历史依赖库", "");
    try {
      content.member(owner, other, uid(reader), "REVIEWER");
      long source =
          content.upload(owner, other, "历史住宿.txt", "住宿秘密正文".getBytes(StandardCharsets.UTF_8));
      content.transition(owner, source, 0, "submit");
      content.transition(reader, source, 1, "approve");
      jdbc.update(
          "UPDATE conversation_turn SET"
              + " engine='mock-v1',prompt_source='NOT_CALLED',strategy='authorized-keyword-v1'"
              + " WHERE id=?",
          turn);
      var dependency = new ConversationService.Evidence(source, 2L, null, null, false);
      String json =
          new com.fasterxml.jackson.databind.ObjectMapper()
              .writeValueAsString(
                  Map.of(
                      "retainedTurns", 1, "omittedTurns", 0, "dependencies", List.of(dependency)));
      jdbc.update("UPDATE conversation_turn SET context_json=? WHERE id=?", json, turn);
      // Include both current readable libraries, while keeping the answer citations in A.
      jdbc.update("UPDATE knowledge_conversation SET scope_json='[]' WHERE id=?", id);
      assertEquals(409, failure(() -> conversion.save(owner, id, turn, 1)));
      assertEquals(
          0,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM personal_note_origin WHERE owner_id=?",
              Long.class,
              uid(owner)));
    } finally {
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
              "document_task")) {
        jdbc.update(
            "DELETE FROM "
                + table
                + " WHERE document_id IN (SELECT id FROM knowledge_document WHERE library_id=?)",
            other);
      }
      jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", other);
      jdbc.update("DELETE FROM library_member WHERE library_id=?", other);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", other);
    }
  }

  @Test
  void conversionPreservesQuestionMockOriginAndVersionWithoutEmbeddingSourceInEditableBody()
      throws Exception {
    var d = chat(owner);
    var saved = conversion.save(owner, d.conversation().id(), d.turns().getFirst().id(), 1);
    assertEquals("CONVERSATION", saved.origin());
    assertTrue(saved.content().contains("模拟回答"));
    assertTrue(saved.content().contains("差旅"));
    assertFalse(saved.content().contains("秘密正文"));
    var origin = origins.detail(owner, saved.id());
    assertEquals(2, origin.evidence().getFirst().version());
    assertEquals(document, origin.evidence().getFirst().documentId());
    assertEquals(
        saved.id(),
        conversion.save(owner, d.conversation().id(), d.turns().getFirst().id(), 1).id());
    var out = new ByteArrayOutputStream();
    notes.exportMarkdown(owner, saved.id(), 0, (name, size) -> out);
    var md = out.toString(StandardCharsets.UTF_8);
    assertTrue(md.contains("AI来源标记"));
    assertTrue(md.contains("版本：2"));
    assertTrue(md.contains("秘密正文"));
    assertEquals(
        404,
        failure(
            () -> conversion.save(reader, d.conversation().id(), d.turns().getFirst().id(), 1)));
  }

  @Test
  void versionConflictAndUnavailableEvidenceRejectConversion() {
    var d = chat(owner);
    long id = d.conversation().id(), turn = d.turns().getFirst().id();
    assertEquals(409, failure(() -> conversion.save(owner, id, turn, 0)));
    assertEquals(404, failure(() -> conversion.save(owner, id, turn + 999999, 1)));
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    assertEquals(409, failure(() -> conversion.save(owner, id, turn, 1)));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM personal_note_origin WHERE owner_id=?", Long.class, uid(owner)));
  }

  @Test
  void markdownKeepsLiteralMultilingualTitleAndUsesPortableFilename() throws Exception {
    var title = "审阅,\n[记录]:/\\\u202E" + "📎".repeat(78);
    String body = "|条目|状态|\n|---|---|\n|资料|已核对|";
    long id = notes.create(owner, title, body);
    var output = new ByteArrayOutputStream();
    notes.exportMarkdown(
        owner,
        id,
        0,
        (name, length) -> {
          assertTrue(name.startsWith("笔记-" + id + "-"));
          assertTrue(name.endsWith(".md"));
          assertTrue(name.getBytes(StandardCharsets.UTF_8).length < 255);
          assertFalse(name.matches(".*[\\\\/:*?\"<>|\\p{Cc}\\p{Cf}].*"));
          return output;
        });
    String markdown = output.toString(StandardCharsets.UTF_8);
    assertTrue(markdown.startsWith("# 审阅, \\[记录\\]:/"));
    assertTrue(markdown.contains("\n\n" + body + "\n"));
    assertFalse(markdown.contains("\u202E"));
  }

  @Test
  void revocationBlocksEditedContentHistorySearchAndExport() throws Exception {
    var saved = saved(owner);
    notes.update(owner, saved.id(), "派生秘密标题", "手动整理后的派生秘密内容", 0);
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    var hidden = notes.get(owner, saved.id());
    assertTrue(hidden.restricted());
    assertEquals("", hidden.content());
    assertFalse(hidden.title().contains("秘密"));
    assertTrue(notes.search(owner, "派生秘密").isEmpty());
    assertTrue(notes.list(owner).stream().anyMatch(n -> n.id() == saved.id() && n.restricted()));
    assertEquals(404, failure(() -> notes.history(owner, saved.id())));
    assertEquals(404, failure(() -> notes.revision(owner, saved.id(), 0)));
    assertEquals(404, failure(() -> notes.update(owner, saved.id(), "改写", "正文", 1)));
    assertEquals(404, failure(() -> notes.restore(owner, saved.id(), 1, 0)));
    assertEquals(404, failure(() -> origins.detail(owner, saved.id())));
    assertThrows(
        ApiException.class,
        () ->
            notes.exportMarkdown(
                owner,
                saved.id(),
                1,
                (name, size) -> {
                  fail("Restricted output began");
                  return new ByteArrayOutputStream();
                }));
    groups.deleteNote(owner, saved.id(), 1);
    assertEquals(404, failure(() -> notes.get(owner, saved.id())));
  }

  @Test
  void sourceExpiryAndLibraryRevocationApplyToSavedNotes() {
    var a = saved(owner);
    var b = saved(reader);
    jdbc.update(
        "UPDATE document_metadata SET expires_at=? WHERE document_id=?",
        java.sql.Timestamp.from(Instant.parse("2000-01-01T00:00:00Z")),
        document);
    assertTrue(notes.get(owner, a.id()).restricted());
    jdbc.update("UPDATE document_metadata SET expires_at=NULL WHERE document_id=?", document);
    assertFalse(notes.get(owner, a.id()).restricted());
    jdbc.update(
        "DELETE FROM library_member WHERE library_id=? AND user_id=?", library, uid(reader));
    assertTrue(notes.get(reader, b.id()).restricted());
  }

  @Test
  void conversationDeletionRetainsNoteAndItsDynamicProvenance() {
    var saved = saved(owner);
    var origin = origins.detail(owner, saved.id());
    conversations.delete(owner, origin.conversationId());
    assertFalse(notes.get(owner, saved.id()).restricted());
    assertEquals(document, origins.detail(owner, saved.id()).evidence().getFirst().documentId());
    jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
    assertTrue(notes.get(owner, saved.id()).restricted());
  }

  @Test
  void conversionAuditFailureRollsBackNoteRevisionAndOriginTogether() {
    var d = chat(owner);
    doThrow(new IllegalStateException("audit failed"))
        .when(audit)
        .record(eq(owner), eq("CONVERSATION_SAVED_TO_NOTE"), eq("NOTE"), anyLong());
    assertThrows(
        IllegalStateException.class,
        () -> conversion.save(owner, d.conversation().id(), d.turns().getFirst().id(), 1));
    assertEquals(1, notes.list(owner).size());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM personal_note_origin WHERE owner_id=?", Long.class, uid(owner)));
  }

  @Test
  void concurrentConversionRetriesCreateOneNote() throws Exception {
    var d = chat(owner);
    var gate = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var a =
          pool.submit(
              () -> {
                gate.await();
                return conversion
                    .save(owner, d.conversation().id(), d.turns().getFirst().id(), 1)
                    .id();
              });
      var b =
          pool.submit(
              () -> {
                gate.await();
                return conversion
                    .save(owner, d.conversation().id(), d.turns().getFirst().id(), 1)
                    .id();
              });
      gate.countDown();
      assertEquals(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
    }
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM personal_note_origin WHERE owner_id=?", Long.class, uid(owner)));
  }

  @Test
  void simultaneousRestoreRetriesReturnOneStableSnapshotAndCreateOneHistoryEntry()
      throws Exception {
    notes.update(owner, note, "较新标题", "较新正文", 0);
    var key = UUID.randomUUID();
    var gate = new CountDownLatch(1);
    NoteService.Note restored;
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      Callable<NoteService.Note> restore =
          () -> {
            gate.await();
            return notes.restore(owner, note, 1, 0, key);
          };
      var first = executor.submit(restore);
      var second = executor.submit(restore);
      gate.countDown();
      restored = first.get(15, TimeUnit.SECONDS);
      assertEquals(restored, second.get(15, TimeUnit.SECONDS));
    }
    assertEquals(2, restored.version());
    assertEquals("正文稀有词", restored.content());
    assertNotNull(restored.updatedAt());
    assertEquals(
        List.of(2L, 1L, 0L),
        notes.history(owner, note).stream().map(NoteService.Revision::version).toList());
    assertEquals(restored.updatedAt(), notes.history(owner, note).getFirst().createdAt());

    var current = notes.update(owner, note, "又一次编辑", "保留其他终端的新正文", 2);
    assertEquals(restored, notes.restore(owner, note, 1, 0, key));
    assertEquals(current, notes.get(owner, note));
    assertEquals(409, failure(() -> notes.restore(owner, note, 3, 0, key)));
    assertEquals(409, failure(() -> notes.restore(owner, note, 1, 1, key)));
    assertEquals(409, failure(() -> notes.restore(owner, note, 1, 0, UUID.randomUUID())));
    assertEquals(
        List.of(3L, 2L, 1L, 0L),
        notes.history(owner, note).stream().map(NoteService.Revision::version).toList());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='NOTE_VERSION_RESTORED'"
                + " AND resource_id=?",
            Long.class,
            owner,
            note + ":0"));
  }

  @Test
  void restoreReceiptStillRequiresOwnershipAndLiveSourcesAndIsRemovedWithNote() {
    var derived = saved(owner);
    notes.update(owner, derived.id(), "整理", "派生笔记整理正文", 0);
    var key = UUID.randomUUID();
    var restored = notes.restore(owner, derived.id(), 1, 0, key);
    assertEquals("CONVERSATION", restored.origin());
    assertEquals(restored, notes.restore(owner, derived.id(), 1, 0, key));
    assertEquals(404, failure(() -> notes.restore(reader, derived.id(), 1, 0, key)));
    assertEquals(404, failure(() -> notes.restore(admin, derived.id(), 2, 0, key)));
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    assertEquals(404, failure(() -> notes.restore(owner, derived.id(), 1, 0, key)));
    var hidden = notes.get(owner, derived.id());
    assertTrue(hidden.restricted());
    assertNull(hidden.updatedAt());
    assertEquals(2, hidden.version());
    groups.deleteNote(owner, derived.id(), 2);
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM note_restore_request WHERE note_id=?", Long.class, derived.id()));
  }

  @Test
  void failedRestoreAuditRollsBackTheSnapshotAndCanRetryWithItsOriginalKey() {
    notes.update(owner, note, "当前标题", "当前正文", 0);
    var key = UUID.randomUUID();
    doThrow(new IllegalStateException("audit failed"))
        .doCallRealMethod()
        .when(audit)
        .record(owner, "NOTE_VERSION_RESTORED", "NOTE", note + ":0");
    assertThrows(IllegalStateException.class, () -> notes.restore(owner, note, 1, 0, key));
    assertEquals(1, notes.get(owner, note).version());
    assertEquals(2, notes.history(owner, note).size());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM note_restore_request WHERE note_id=?", Long.class, note));
    assertEquals(2, notes.restore(owner, note, 1, 0, key).version());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM note_restore_request WHERE note_id=?", Long.class, note));
  }

  @Test
  void restoreHttpKeepsLegacyVersionFenceAndValidatesOptionalUniqueHeader() throws Exception {
    notes.update(owner, note, "当前标题", "当前正文", 0);
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, owner));
    String route = "/api/notes/" + note + "/restore";
    String body = "{\"currentVersion\":1,\"targetVersion\":0}";
    String key = UUID.randomUUID().toString();
    mvc.perform(
            post(route)
                .with(user(owner))
                .session(session)
                .with(csrf())
                .header("Idempotency-Key", "malformed")
                .contentType("application/json")
                .content(body))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post(route)
                .with(user(owner))
                .session(session)
                .with(csrf())
                .header("Idempotency-Key", key, key)
                .contentType("application/json")
                .content(body))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post(route)
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.updatedAt").isString())
        .andExpect(jsonPath("$.version").value(2));
    mvc.perform(
            post(route)
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isConflict());
    assertEquals(3, notes.history(owner, note).size());
  }

  @Test
  void writingPreflightUsesSavedUnicodeSelectionWithoutEchoOrSideEffects() throws Exception {
    notes.update(owner, note, "不回显的标题", "前😀后\n不回显的正文", 0);
    String request =
        """
        {"version":1,"startUtf16":1,"endUtf16":4,"operation":"TRANSLATE","targetLanguage":"en"}
        """;
    int revisions = notes.history(owner, note).size();
    Long calls =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE user_id=?", Long.class, uid(owner));

    mvc.perform(writingRequest(owner, note, request).with(csrf()))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.version").value(1))
        .andExpect(jsonPath("$.startUtf16").value(1))
        .andExpect(jsonPath("$.endUtf16").value(4))
        .andExpect(jsonPath("$.characters").value(2))
        .andExpect(jsonPath("$.operation").value("TRANSLATE"))
        .andExpect(jsonPath("$.targetLanguage").value("en"))
        .andExpect(jsonPath("$.content").doesNotExist())
        .andExpect(jsonPath("$.selection").doesNotExist())
        .andExpect(jsonPath("$.title").doesNotExist())
        .andExpect(jsonPath("$.token").doesNotExist());

    assertEquals(1, notes.get(owner, note).version());
    assertEquals(revisions, notes.history(owner, note).size());
    assertEquals(
        calls,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE user_id=?", Long.class, uid(owner)));
  }

  @Test
  void writingPreflightRejectsStaleVersionAndUntrustedCoordinates() throws Exception {
    notes.update(owner, note, "选区校验", "　😀" + "字".repeat(4001), 0);
    for (String invalid :
        List.of(
            "{\"version\":1,\"startUtf16\":2,\"endUtf16\":3,\"operation\":\"REPHRASE\"}",
            "{\"version\":1,\"startUtf16\":0,\"endUtf16\":1,\"operation\":\"REPHRASE\"}",
            "{\"version\":1,\"startUtf16\":3,\"endUtf16\":4004,\"operation\":\"SUMMARIZE\"}",
            "{\"version\":1,\"startUtf16\":3,\"endUtf16\":4005,\"operation\":\"EXPAND\"}",
            "{\"version\":1.0,\"startUtf16\":1,\"endUtf16\":3,\"operation\":\"REPHRASE\"}",
            "{\"version\":1,\"startUtf16\":1,\"endUtf16\":3,\"operation\":\"OTHER\"}",
            "{\"version\":1,\"startUtf16\":1,\"endUtf16\":3,\"operation\":\"TRANSLATE\"}",
            "{\"version\":1,\"startUtf16\":1,\"endUtf16\":3,\"operation\":\"REPHRASE\",\"targetLanguage\":\"en\"}",
            "{\"version\":1,\"startUtf16\":1,\"endUtf16\":3,\"operation\":\"REPHRASE\",\"text\":\"任意文本\"}")) {
      mvc.perform(writingRequest(owner, note, invalid).with(csrf()))
          .andExpect(status().isBadRequest());
    }
    mvc.perform(
            writingRequest(
                    owner,
                    note,
                    "{\"version\":0,\"startUtf16\":1,\"endUtf16\":3,\"operation\":\"REPHRASE\"}")
                .with(csrf()))
        .andExpect(status().isConflict());
  }

  @Test
  void writingPreflightRequiresCsrfOwnerAndCurrentOriginPermission() throws Exception {
    var derived = saved(owner);
    String request =
        "{\"version\":"
            + derived.version()
            + ",\"startUtf16\":0,\"endUtf16\":1,\"operation\":\"EXPAND\"}";
    mvc.perform(writingRequest(owner, derived.id(), request)).andExpect(status().isForbidden());
    mvc.perform(writingRequest(admin, derived.id(), request).with(csrf()))
        .andExpect(status().isNotFound());
    mvc.perform(writingRequest(reader, derived.id(), request).with(csrf()))
        .andExpect(status().isNotFound());
    mvc.perform(writingRequest(owner, derived.id(), request).with(csrf()))
        .andExpect(status().isOk());
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    mvc.perform(writingRequest(owner, derived.id(), request).with(csrf()))
        .andExpect(status().isNotFound());
  }

  private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder writingRequest(
      String actor, long id, String request) {
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, actor));
    return post("/api/notes/" + id + "/writing/preflight")
        .with(user(actor))
        .session(session)
        .contentType("application/json")
        .content(request);
  }

  @Test
  void deleteNoteRejectsWrongOwnerAndStaleVersionAndRollsBackAuditFailure() {
    assertEquals(404, failure(() -> groups.deleteNote(admin, note, 0)));
    assertEquals(409, failure(() -> groups.deleteNote(owner, note, 1)));
    doThrow(new IllegalStateException("audit failed"))
        .when(audit)
        .record(owner, "NOTE_REMOVED", "NOTE", note);
    assertThrows(IllegalStateException.class, () -> groups.deleteNote(owner, note, 0));
    assertEquals(1, notes.history(owner, note).size());
  }

  @Test
  void credentialsAndCsrfProtectNewEndpoints() throws Exception {
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, owner));
    mvc.perform(
            post("/api/note-groups")
                .with(user(owner))
                .session(session)
                .contentType("application/json")
                .content("{\"kind\":\"TAG\",\"name\":\"标签\"}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/note-groups")
                .with(user(owner))
                .session(session)
                .with(csrf())
                .contentType("application/json")
                .content("{\"kind\":\"TAG\",\"name\":\"标签\"}"))
        .andExpect(status().isOk());
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    assertEquals(403, failure(() -> groups.groups(owner)));
    assertEquals(403, failure(() -> notes.get(owner, note)));
    jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username=?", owner);
    assertEquals(401, failure(() -> notes.list(owner)));
  }
}
