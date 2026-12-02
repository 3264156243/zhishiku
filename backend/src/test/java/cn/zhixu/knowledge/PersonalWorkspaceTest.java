package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.notes.NoteService;
import cn.zhixu.knowledge.search.FulltextSearchService;
import cn.zhixu.knowledge.search.PersonalSearchService;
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
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class PersonalWorkspaceTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired GovernanceService governance;
  @Autowired DocumentMetadataService metadata;
  @Autowired PersonalSearchService workspace;
  @Autowired FulltextSearchService search;
  @Autowired NoteService notes;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  String owner, reader, other;
  long library, document;

  @BeforeEach
  void setup() throws Exception {
    try (var c = jdbc.getDataSource().getConnection()) {
      String url = c.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Disposable database only");
    }
    String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "workspace_owner_" + suffix;
    reader = "workspace_reader_" + suffix;
    other = "workspace_other_" + suffix;
    for (String user : List.of(owner, reader, other))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,'USER')",
          user,
          user);
    library = content.createLibrary(owner, "个人工作区库", "");
    content.member(owner, library, id(reader), "REVIEWER");
    document =
        content.upload(owner, library, "授权差旅制度.txt", "差旅正文".getBytes(StandardCharsets.UTF_8));
    content.transition(owner, document, 0, "submit");
    content.transition(reader, document, 1, "approve");
  }

  long id(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  int failure(Runnable r) {
    return assertThrows(ApiException.class, r::run).status;
  }

  @AfterEach
  void clean() {
    for (long target :
        jdbc.query(
            "SELECT id FROM knowledge_library WHERE owner_id=?",
            (row, index) -> row.getLong(1),
            id(owner))) {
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
            target);
      jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", target);
      jdbc.update("DELETE FROM library_member WHERE library_id=?", target);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", target);
    }
    for (String actor : List.of(owner, reader, other)) {
      jdbc.update(
          "DELETE FROM note_revision WHERE note_id IN (SELECT id FROM personal_note WHERE"
              + " owner_id=?)",
          id(actor));
      jdbc.update("DELETE FROM personal_note WHERE owner_id=?", id(actor));
      jdbc.update("DELETE FROM audit_event WHERE actor=?", actor);
      jdbc.update("DELETE FROM app_user WHERE username=?", actor);
    }
  }

  @Test
  void historyIsPrivateDeduplicatedCappedAndDeleteCannotTargetOthers() {
    workspace.remember(owner, "差旅", "exact", library);
    long old = workspace.history(owner).getFirst().id();
    workspace.remember(owner, "差旅", "exact", library);
    assertEquals(1, workspace.history(owner).size());
    assertTrue(workspace.history(owner).getFirst().id() > old);
    long current = workspace.history(owner).getFirst().id();
    workspace.clearHistory(other, current);
    assertEquals(1, workspace.history(owner).size());
    assertTrue(workspace.history(other).isEmpty());
    for (int n = 0; n < 51; n++) workspace.remember(owner, "关键词" + n, "fulltext", null);
    assertEquals(50, workspace.history(owner).size());
    assertEquals("关键词50", workspace.history(owner).getFirst().query());
    workspace.clearHistory(owner, null);
    assertTrue(workspace.history(owner).isEmpty());
  }

  @Test
  void historyStoresOnlyTypedQueryAndRejectsInvalidScopeAndInput() {
    for (String q : List.of(" ", "a".repeat(257), "bad\nquery"))
      assertEquals(400, failure(() -> workspace.remember(owner, q, "exact", null)));
    assertEquals(400, failure(() -> workspace.remember(owner, "正常", "unknown", null)));
    assertEquals(404, failure(() -> workspace.remember(other, "差旅", "exact", library)));
    assertTrue(workspace.history(owner).isEmpty());
  }

  @Test
  void revokedHistoryScopeDoesNotExposeLibraryNameOrIdentifier() {
    workspace.remember(reader, "本人输入", "exact", library);
    content.revoke(owner, library, id(reader));
    var row = workspace.history(reader).getFirst();
    assertTrue(row.scopeUnavailable());
    assertNull(row.libraryId());
    assertNull(row.libraryName());
    assertEquals("本人输入", row.query());
  }

  @Test
  void multiLibraryHistoryDeduplicatesAndHidesTheWholeScopeAfterRevocation() {
    long second = content.createLibrary(owner, "历史第二知识库", "");
    try {
      content.member(owner, second, id(reader), "READER");
      workspace.rememberScope(reader, "多库资料", "exact", List.of(second, library));
      workspace.rememberScope(reader, "多库资料", "exact", List.of(library, second));
      var history = workspace.history(reader);
      assertEquals(1, history.size());
      assertEquals(List.of(library, second), history.getFirst().libraryIds());
      assertEquals(List.of("个人工作区库", "历史第二知识库"), history.getFirst().libraryNames());
      assertEquals(
          400,
          failure(
              () -> workspace.rememberScope(reader, "重复范围", "exact", List.of(library, library))));
      content.revoke(owner, second, id(reader));
      assertEquals(
          404,
          failure(() -> workspace.rememberScope(reader, "撤权后", "exact", List.of(library, second))));
      var redacted = workspace.history(reader).getFirst();
      assertTrue(redacted.scopeUnavailable());
      assertTrue(redacted.libraryIds().isEmpty());
      assertTrue(redacted.libraryNames().isEmpty());
      assertEquals("多库资料", redacted.query());
      workspace.clearHistory(reader, null);
      assertTrue(workspace.history(reader).isEmpty());
    } finally {
      jdbc.update("DELETE FROM library_member WHERE library_id=?", second);
      jdbc.update("DELETE FROM knowledge_library WHERE id=?", second);
    }
  }

  @Test
  void favoritesArePrivateIdempotentAndCurrentAclControlsCaptions() {
    workspace.favorite(reader, document);
    workspace.favorite(reader, document);
    assertEquals(1, workspace.favorites(reader).size());
    assertTrue(workspace.favorites(other).isEmpty());
    workspace.removeFavorite(other, document);
    assertEquals(1, workspace.favorites(reader).size());
    governance.access(
        owner, document, true, List.of(id(owner)), content.read(owner, document).version());
    assertTrue(workspace.favorites(reader).isEmpty());
    assertEquals(404, failure(() -> workspace.favorite(reader, document)));
    workspace.removeFavorite(reader, null);
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM personal_document_favorite WHERE user_id=?",
            Long.class,
            id(reader)));
  }

  @Test
  void favoritesRecheckMembershipAndArchivedLibrariesRemainReadable() {
    workspace.favorite(reader, document);
    governance.lifecycle(
        owner,
        library,
        "archive",
        jdbc.queryForObject(
            "SELECT version FROM knowledge_library WHERE id=?", Long.class, library));
    assertEquals(1, workspace.favorites(reader).size());
    governance.lifecycle(
        owner,
        library,
        "activate",
        jdbc.queryForObject(
            "SELECT version FROM knowledge_library WHERE id=?", Long.class, library));
    content.revoke(owner, library, id(reader));
    assertTrue(workspace.favorites(reader).isEmpty());
  }

  @Test
  void unpublishedAndDeletedDocumentsCannotBeAdded() {
    long draft = content.upload(owner, library, "未发布.txt", "未发布".getBytes(StandardCharsets.UTF_8));
    assertEquals(404, failure(() -> workspace.favorite(owner, draft)));
    workspace.favorite(reader, document);
    governance.deleteDocument(owner, document, 2);
    assertTrue(workspace.favorites(reader).isEmpty());
  }

  @Test
  void suggestionsOnlyUseAuthorizedActivePublishedDataAndHaveNoCountOrSnippet() {
    assertEquals(
        List.of("授权差旅制度"),
        workspace.suggestions(reader, "差旅", library).stream()
            .map(PersonalSearchService.Suggestion::query)
            .toList());
    assertTrue(workspace.suggestions(other, "差旅", null).isEmpty());
    metadata.saveValidity(owner, document, null, Instant.parse("2000-01-01T00:00:00Z"), null, 2);
    assertTrue(workspace.suggestions(reader, "差旅", library).isEmpty());
    assertTrue(workspace.suggestions(reader, "", library).isEmpty());
  }

  @Test
  void selectedSuggestionsUseOnlyRequestedReadableLibrariesAndRecheckRevocation() {
    long second = content.createLibrary(owner, "第二个建议库", "");
    long outside = content.createLibrary(owner, "范围外建议库", "");
    for (long target : List.of(second, outside)) {
      content.member(owner, target, id(reader), "REVIEWER");
      long item =
          content.upload(
              owner, target, "差旅建议" + target + ".txt", "差旅建议".getBytes(StandardCharsets.UTF_8));
      content.transition(owner, item, 0, "submit");
      content.transition(reader, item, 1, "approve");
    }
    assertEquals(
        Set.of("授权差旅制度", "差旅建议" + second),
        new HashSet<>(
            workspace.suggestionsSelected(reader, "差旅", List.of(library, second)).stream()
                .map(PersonalSearchService.Suggestion::query)
                .toList()));
    assertEquals(
        404, failure(() -> workspace.suggestionsSelected(other, "差旅", List.of(library, second))));
    content.revoke(owner, second, id(reader));
    assertEquals(
        404, failure(() -> workspace.suggestionsSelected(reader, "差旅", List.of(library, second))));
    assertEquals(1, workspace.suggestionsSelected(reader, "差旅", List.of(library)).size());
  }

  @Test
  void suggestionEndpointRejectsAmbiguousUnknownAndInvalidScopeParameters() throws Exception {
    mvc.perform(
            get("/api/search/suggestions")
                .with(user(owner))
                .session(session())
                .param("q", "差旅")
                .param("libraryIds", String.valueOf(library)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].query").value("授权差旅制度"));
    mvc.perform(
            get("/api/search/suggestions")
                .with(user(owner))
                .session(session())
                .param("q", "差旅")
                .param("libraryIds", library + "," + library))
        .andExpect(status().isBadRequest());
    mvc.perform(
            get("/api/search/suggestions")
                .with(user(owner))
                .session(session())
                .param("q", "差旅")
                .param("libraryId", String.valueOf(library))
                .param("libraryIds", String.valueOf(library)))
        .andExpect(status().isBadRequest());
    mvc.perform(
            get("/api/search/suggestions")
                .with(user(owner))
                .session(session())
                .param("q", "差旅", "第二个词"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            get("/api/search/suggestions")
                .with(user(owner))
                .session(session())
                .param("q", "差旅")
                .param("userId", String.valueOf(id(reader))))
        .andExpect(status().isBadRequest());
    assertEquals(400, failure(() -> workspace.suggestionsSelected(reader, "差旅", List.of())));
  }

  @Test
  void suggestionsUseTitlesOnlyAndMarkLocalSpellingCandidates() {
    assertTrue(workspace.suggestions(reader, "正文", library).isEmpty());
    assertEquals("TITLE", workspace.suggestions(reader, "差旅", library).getFirst().kind());
    var similar = workspace.suggestions(reader, "差泼制度", library);
    assertEquals(List.of(new PersonalSearchService.Suggestion("授权差旅制度", "SIMILAR_TITLE")), similar);
    content.upload(owner, library, "秘密并购方案.txt", "尚未发布".getBytes(StandardCharsets.UTF_8));
    assertTrue(workspace.suggestions(reader, "秘密并购", library).isEmpty());
    governance.access(owner, document, true, List.of(id(owner)), 2);
    assertTrue(workspace.suggestions(reader, "差泼制度", library).isEmpty());
    assertTrue(workspace.suggestions(reader, "差旅", library).isEmpty());
  }

  @Test
  void suggestionMatchingEscapesWildcardsAndUsesUnicodeCodePointLimit() {
    assertTrue(workspace.suggestions(reader, "%", library).isEmpty());
    assertTrue(workspace.suggestions(reader, "_", library).isEmpty());
    assertTrue(workspace.suggestions(reader, "!", library).isEmpty());
    assertTrue(workspace.suggestions(reader, "𠮷".repeat(256), library).isEmpty());
    assertEquals(400, failure(() -> workspace.suggestions(reader, "𠮷".repeat(257), library)));
    assertEquals(400, failure(() -> workspace.suggestions(reader, "坏\n词", library)));
    assertEquals(
        400, failure(() -> workspace.suggestionsSelected(reader, "", List.of(library, library))));
    assertEquals(400, failure(() -> workspace.suggestions(reader, "", 0L)));
    assertEquals(404, failure(() -> workspace.suggestions(other, "", library)));
    assertEquals(404, failure(() -> workspace.suggestionsSelected(other, "", List.of(library))));
  }

  @Test
  void suggestionDictionaryIsBoundedButDirectTitleSearchStillWorks() {
    // SQL fixtures only vary title cardinality; no parsed body or extra authorization is needed.
    for (int index = 0; index < 201; index++)
      jdbc.update(
          "INSERT INTO knowledge_document(library_id,author_id,title,filename,content,"
              + "original_data,sha256,byte_size,status,parse_state) SELECT"
              + " library_id,author_id,?,filename,'',original_data,?,byte_size,'PUBLISHED','READY'"
              + " FROM knowledge_document WHERE id=?",
          "普通资料" + index,
          String.format("%064d", index),
          document);
    assertTrue(workspace.suggestions(reader, "差泼制度", library).isEmpty());
    assertEquals("TITLE", workspace.suggestions(reader, "授权差旅制度", library).getFirst().kind());
    assertTrue(workspace.suggestions(reader, "普通资料", library).size() <= 5);
  }

  @Test
  void suggestionResponsesDoNotExposeIdsSnippetsOrCountsAndCannotBeCached() throws Exception {
    mvc.perform(
            get("/api/search/suggestions")
                .with(user(owner))
                .session(session())
                .param("q", "差泼制度")
                .param("libraryId", String.valueOf(library)))
        .andExpect(status().isOk())
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
        .andExpect(jsonPath("$[0].query").value("授权差旅制度"))
        .andExpect(jsonPath("$[0].kind").value("SIMILAR_TITLE"))
        .andExpect(jsonPath("$[0].id").doesNotExist())
        .andExpect(jsonPath("$[0].snippet").doesNotExist())
        .andExpect(jsonPath("$[0].total").doesNotExist());
  }

  @Test
  void suggestionsAndQuickSearchRecheckDerivedSourceAuthorization() {
    long source = content.createLibrary(owner, "建议来源库", "");
    content.member(owner, source, id(reader), "READER");
    // Synthetic lineage isolates the shared source-authorization predicate from note creation.
    jdbc.update(
        "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        document,
        source);
    assertFalse(workspace.suggestions(reader, "差泼制度", library).isEmpty());
    assertEquals(1, search.quick(reader, "差旅", library, null, "exact").total());
    content.revoke(owner, source, id(reader));
    assertTrue(workspace.suggestions(reader, "差泼制度", library).isEmpty());
    assertTrue(workspace.suggestions(reader, "差旅", library).isEmpty());
    assertEquals(0, search.quick(reader, "差旅", library, null, "exact").total());
  }

  @Test
  void quickSearchUsesFixedFiveAndNeverRecordsSearchStatisticsOrHistory() throws Exception {
    long before =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM usage_metric WHERE library_id=?", Long.class, library);
    for (String q : List.of("差旅", "不存在", "")) {
      mvc.perform(
              get("/api/search/quick")
                  .with(user(owner))
                  .session(session())
                  .param("q", q)
                  .param("libraryId", String.valueOf(library)))
          .andExpect(status().isOk())
          .andExpect(
              header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
          .andExpect(jsonPath("$.page").value(1))
          .andExpect(jsonPath("$.pageSize").value(5));
      search.quick(reader, q, null, List.of(library), "exact");
      search.quick(reader, q, null, null, "fulltext");
      workspace.suggestions(reader, q, library);
    }
    assertEquals(
        before,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM usage_metric WHERE library_id=?", Long.class, library));
    assertTrue(workspace.history(owner).isEmpty());
    assertTrue(workspace.history(reader).isEmpty());
  }

  @Test
  void quickSearchValidatesEmptyInputScopesAndRejectsUnknownParameters() throws Exception {
    assertEquals(400, failure(() -> search.quick(reader, "", null, List.of(), "fulltext")));
    assertEquals(
        400, failure(() -> search.quick(reader, "", null, List.of(library, library), "fulltext")));
    assertEquals(400, failure(() -> search.quick(reader, "", 0L, null, "fulltext")));
    assertEquals(
        400, failure(() -> search.quick(reader, "", library, List.of(library), "fulltext")));
    assertEquals(404, failure(() -> search.quick(other, "", library, null, "fulltext")));
    assertEquals(404, failure(() -> search.quick(other, "", null, List.of(library), "fulltext")));
    for (String key : List.of("page", "pageSize", "userId", "includeInactive", "folderId"))
      mvc.perform(get("/api/search/quick").with(user(owner)).session(session()).param(key, "1"))
          .andExpect(status().isBadRequest());
    mvc.perform(get("/api/search/quick").with(user(owner)).session(session()).param("q", "a", "b"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            get("/api/search/quick").with(user(owner)).session(session()).param("mode", "semantic"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            get("/api/search/quick").with(user(owner)).session(session()).param("libraryIds", ""))
        .andExpect(status().isBadRequest());
  }

  @Test
  void quickSearchFiltersAclValidityAndWholeSelectedScope() {
    assertEquals(1, search.quick(reader, "差旅", null, List.of(library), "exact").total());
    governance.access(owner, document, true, List.of(id(owner)), 2);
    assertEquals(0, search.quick(reader, "差旅", library, null, "exact").total());
    assertEquals(1, search.quick(owner, "差旅", library, null, "exact").total());
    metadata.saveValidity(owner, document, null, Instant.parse("2000-01-01T00:00:00Z"), null, 3);
    assertEquals(0, search.quick(owner, "差旅", library, null, "exact").total());
    long second = content.createLibrary(owner, "快捷第二库", "");
    assertEquals(
        404, failure(() -> search.quick(reader, "", null, List.of(library, second), "exact")));
    content.member(owner, second, id(reader), "READER");
    assertEquals(0, search.quick(reader, "", null, List.of(library, second), "exact").total());
    content.revoke(owner, second, id(reader));
    assertEquals(
        404, failure(() -> search.quick(reader, "差旅", null, List.of(library, second), "exact")));
  }

  @Test
  void historyAndFavoriteAuditFailuresRollbackActualCommittedChanges() {
    doThrow(new IllegalStateException("audit failure"))
        .when(audit)
        .record(owner, "SEARCH_HISTORY_RECORDED", "USER", id(owner));
    assertThrows(
        IllegalStateException.class, () -> workspace.remember(owner, "差旅", "exact", library));
    assertTrue(workspace.history(owner).isEmpty());
    doThrow(new IllegalStateException("audit failure"))
        .when(audit)
        .record(owner, "DOCUMENT_FAVORITED", "DOCUMENT", document);
    assertThrows(IllegalStateException.class, () -> workspace.favorite(owner, document));
    assertTrue(workspace.favorites(owner).isEmpty());
  }

  @Test
  void concurrentHistoryWritesDeduplicateWithoutUniqueKeyFailures() throws Exception {
    var gate = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var first =
          executor.submit(
              () -> {
                gate.await();
                workspace.remember(owner, "并发", "exact", null);
                return true;
              });
      var second =
          executor.submit(
              () -> {
                gate.await();
                workspace.remember(owner, "并发", "exact", null);
                return true;
              });
      gate.countDown();
      assertTrue(first.get(10, TimeUnit.SECONDS));
      assertTrue(second.get(10, TimeUnit.SECONDS));
    }
    assertEquals(1, workspace.history(owner).size());
  }

  @Test
  void noteExportPreservesMarkdownAndDoesNotResolveAttachments() throws Exception {
    String markdown =
        "|标题|内容|\n"
            + "|--|--|\n"
            + "|中文|值|\n\n"
            + "[受限引用](/api/documents/999)\n"
            + "![附件](http://127.0.0.1:1/no-request)";
    long note = notes.create(owner, "中文:/标题\r\n", markdown);
    var output = new ByteArrayOutputStream();
    notes.exportMarkdown(
        owner,
        note,
        0,
        (name, size) -> {
          assertTrue(name.endsWith(".md"));
          assertFalse(name.matches(".*[\\r\\n/:*?\"<>|].*"));
          return output;
        });
    String value = output.toString(StandardCharsets.UTF_8);
    assertTrue(value.contains(markdown));
    assertTrue(value.startsWith("# 中文:/标题  \n"));
    assertEquals(
        404,
        failure(
            () -> {
              try {
                notes.exportMarkdown(
                    other,
                    note,
                    0,
                    (name, size) -> {
                      fail("Unauthorized export started");
                      return output;
                    });
              } catch (IOException e) {
                throw new UncheckedIOException(e);
              }
            }));
    assertEquals(
        409,
        failure(
            () -> {
              try {
                notes.exportMarkdown(owner, note, 1, (name, size) -> output);
              } catch (IOException e) {
                throw new UncheckedIOException(e);
              }
            }));
  }

  @Test
  void failedNoteOutputDoesNotProduceSuccessfulExportAudit() {
    long note = notes.create(owner, "失败导出", "正文");
    assertThrows(
        IOException.class,
        () ->
            notes.exportMarkdown(
                owner,
                note,
                0,
                (name, size) -> {
                  throw new IOException("simulated disconnected client");
                }));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND action='NOTE_MARKDOWN_EXPORTED'",
            Long.class,
            owner));
  }

  @Test
  void noteSearchFiltersBeforeLimitAndCannotReadOtherOwners() {
    for (int n = 0; n < 105; n++)
      jdbc.update(
          "INSERT INTO personal_note(owner_id,title,content) VALUES (?,?,?)",
          id(owner),
          "笔记" + n,
          n == 0 ? "稀有正文" : "普通");
    assertEquals(1, notes.search(owner, "稀有正文").size());
    assertTrue(notes.search(other, "稀有正文").isEmpty());
    assertEquals(400, failure(() -> notes.search(owner, "a".repeat(257))));
  }

  @Test
  void disabledAndForcedPasswordAccountsCannotReadWorkspaceOrExport() {
    long note = notes.create(owner, "受保护笔记", "正文");
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    assertEquals(403, failure(() -> workspace.history(owner)));
    assertEquals(403, failure(() -> notes.search(owner, "正文")));
    assertEquals(
        403,
        failure(
            () -> {
              try {
                notes.exportMarkdown(owner, note, 0, (name, size) -> new ByteArrayOutputStream());
              } catch (IOException e) {
                throw new UncheckedIOException(e);
              }
            }));
    jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username=?", owner);
    assertEquals(401, failure(() -> workspace.favorites(owner)));
  }

  MockHttpSession session() {
    var s = new MockHttpSession();
    s.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, owner));
    return s;
  }

  @Test
  void endpointsEnforceSessionCsrfAndOwnerScopedDeletes() throws Exception {
    mvc.perform(get("/api/search/history")).andExpect(status().isUnauthorized());
    mvc.perform(
            post("/api/search/history")
                .with(user(owner))
                .session(session())
                .contentType("application/json")
                .content("{\"query\":\"差旅\",\"mode\":\"exact\"}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/search/history")
                .with(user(owner))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content("{\"query\":\"差旅\",\"mode\":\"exact\"}"))
        .andExpect(status().isNoContent());
    mvc.perform(delete("/api/search/history").with(user(owner)).session(session()).with(csrf()))
        .andExpect(status().isNoContent());
    long note = notes.create(owner, "导出接口", "中文正文");
    mvc.perform(
            get("/api/notes/" + note + "/export?version=0").with(user(owner)).session(session()))
        .andExpect(status().isOk())
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
        .andExpect(content().bytes("# 导出接口\n\n中文正文\n".getBytes(StandardCharsets.UTF_8)));
  }
}
