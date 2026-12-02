package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.search.FulltextSearchService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
class ScopedKnowledgeTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc mvc;
  @Autowired ContentService content;
  @Autowired ConversationService conversations;
  @Autowired FulltextSearchService search;
  long a, b, c, privateLibrary, docA, docB, docC;
  static final String OWNER = "scope_owner";
  static final String READER = "scope_reader";
  static final String REVIEWER = "scope_reviewer";
  static final String TERM = "ScopePolicyFixture";

  @BeforeEach
  void fixture() {
    for (String actor : List.of(OWNER, READER, REVIEWER))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,'USER')",
          actor,
          actor);
    a = content.createLibrary(OWNER, "A", "");
    b = content.createLibrary(OWNER, "B", "");
    c = content.createLibrary(OWNER, "C", "");
    privateLibrary = content.createLibrary(OWNER, "Private", "");
    docA = published(a, "A", true);
    docB = published(b, "B", true);
    docC = published(c, "C", true);
    published(privateLibrary, "Private", false);
  }

  long id(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  long published(long library, String name, boolean shared) {
    content.member(OWNER, library, id(REVIEWER), "REVIEWER");
    if (shared) content.member(OWNER, library, id(READER), "READER");
    long doc =
        content.upload(
            OWNER, library, TERM + " " + name + ".txt", TERM.getBytes(StandardCharsets.UTF_8));
    content.transition(OWNER, doc, 0, "submit");
    content.transition(REVIEWER, doc, 1, "approve");
    return doc;
  }

  @Test
  void multiSearchRanksOnlySelectedAuthorizedLibraries() throws Exception {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    var route = "/api/search/fulltext";
    mvc.perform(
            get(route)
                .param("q", TERM)
                .param("mode", "exact")
                .param("libraryIds", a + "," + b)
                .with(user(READER))
                .session(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(2));
    mvc.perform(
            get(route).param("q", TERM).param("mode", "exact").with(user(READER)).session(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(3));
    mvc.perform(
            get(route)
                .param("q", TERM)
                .param("libraryIds", a + "," + privateLibrary)
                .with(user(READER))
                .session(session))
        .andExpect(status().isNotFound());
    mvc.perform(
            get(route)
                .param("q", TERM)
                .param("libraryIds", a + "," + b)
                .param("libraryId", String.valueOf(c))
                .with(user(READER))
                .session(session))
        .andExpect(status().isBadRequest());
  }

  @Test
  void selectedAuthorsExcludeOutsideScopeAndRestrictedDocuments() throws Exception {
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " ('scope_other_author','unused','Scope Outside Author','USER')");
    long other = id("scope_other_author");
    jdbc.update("UPDATE knowledge_document SET author_id=? WHERE id=?", other, docC);
    assertEquals(
        List.of(id(OWNER)),
        search.authorsSelected(READER, List.of(a, b), false).stream()
            .map(FulltextSearchService.Author::id)
            .toList());
    jdbc.update(
        "UPDATE knowledge_document SET author_id=?,restricted=TRUE WHERE id=?", other, docB);
    assertFalse(
        search.authorsSelected(READER, List.of(a, b), false).stream()
            .anyMatch(author -> author.id() == other));
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(
            get("/api/search/authors")
                .param("libraryIds", a + "," + b)
                .with(user(READER))
                .session(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1));
    mvc.perform(
            get("/api/search/authors")
                .param("libraryIds", a + "," + a)
                .with(user(READER))
                .session(session))
        .andExpect(status().isBadRequest());
    mvc.perform(
            get("/api/search/authors")
                .param("libraryIds", a + "," + b)
                .param("libraryId", String.valueOf(a))
                .with(user(READER))
                .session(session))
        .andExpect(status().isBadRequest());
    content.revoke(OWNER, b, id(READER));
    mvc.perform(
            get("/api/search/authors")
                .param("libraryIds", a + "," + b)
                .with(user(READER))
                .session(session))
        .andExpect(status().isNotFound());
  }

  @Test
  void selectedSearchCombinesFiltersAndUsesStableTimestampPagination() {
    var from = Instant.parse("2026-06-01T00:00:00Z");
    var before = from.plusSeconds(86400);
    for (long document : List.of(docA, docB))
      jdbc.update(
          "UPDATE document_metadata SET updated_at=? WHERE document_id=?",
          java.sql.Timestamp.from(from),
          document);
    jdbc.update("UPDATE knowledge_document SET filename='ScopePolicyFixture.md' WHERE id=?", docB);
    var filters =
        new FulltextSearchService.Filters("md", id(OWNER), from, before, "updated-desc", false);
    var filtered = search.searchSelected(READER, TERM, List.of(a, b), 1, 20, "exact", filters);
    assertEquals(1, filtered.total());
    assertEquals(docB, filtered.items().getFirst().id());
    filters = new FulltextSearchService.Filters(null, null, from, before, "updated-asc", false);
    var first = search.searchSelected(READER, TERM, List.of(b, a), 1, 1, "exact", filters);
    var second = search.searchSelected(READER, TERM, List.of(a, b), 2, 1, "exact", filters);
    assertEquals(2, first.total());
    assertEquals(Math.max(docA, docB), first.items().getFirst().id());
    assertEquals(Math.min(docA, docB), second.items().getFirst().id());
    jdbc.update(
        "UPDATE document_metadata SET updated_at=? WHERE document_id=?",
        java.sql.Timestamp.from(before),
        docB);
    assertEquals(
        1, search.searchSelected(READER, TERM, List.of(a, b), 1, 20, "exact", filters).total());
    content.revoke(OWNER, b, id(READER));
    assertEquals(
        404,
        assertThrows(
                ApiException.class,
                () ->
                    search.searchSelected(
                        READER,
                        TERM,
                        List.of(a, b),
                        1,
                        20,
                        "exact",
                        FulltextSearchService.Filters.defaults()))
            .status);
  }

  @Test
  void scopedConversationRemainsOwnedAndRecomputesReadableLibraries() {
    int status =
        assertThrows(
                ApiException.class,
                () -> conversations.createScoped(READER, List.of(a, privateLibrary), "invalid"))
            .status;
    assertEquals(404, status);
    var selected = conversations.createScoped(READER, List.of(a, b), "两个库");
    var first = conversations.send(READER, selected.id(), 0, UUID.randomUUID().toString(), TERM);
    assertEquals(List.of(a, b), first.turns().getFirst().answerScope().searchedLibraries());
    assertEquals(2, first.turns().getFirst().answerScope().matches().size());
    String uuid = UUID.randomUUID().toString();
    var all = conversations.createScoped(READER, List.of(), "全部");
    var allTurn = conversations.send(READER, all.id(), 0, uuid, TERM);
    assertEquals(List.of(a, b, c), allTurn.turns().getFirst().answerScope().searchedLibraries());
    content.revoke(OWNER, b, id(READER));
    var redacted = conversations.detail(READER, selected.id()).turns().getFirst();
    assertEquals(List.of(a), redacted.answerScope().searchedLibraries());
    assertFalse(redacted.answerScope().matches().stream().anyMatch(e -> e.documentId() == docB));
    assertTrue(redacted.answer().contains("隐藏"));
    var next = conversations.send(READER, selected.id(), 1, UUID.randomUUID().toString(), TERM);
    assertEquals(List.of(a), next.turns().getLast().answerScope().searchedLibraries());
    assertFalse(conversations.list(OWNER).stream().anyMatch(c -> c.id() == selected.id()));
    content.revoke(OWNER, a, id(READER));
    var empty = conversations.send(READER, selected.id(), 2, UUID.randomUUID().toString(), TERM);
    assertTrue(empty.turns().getLast().answerScope().searchedLibraries().isEmpty());
    assertTrue(empty.turns().getLast().evidence().isEmpty());
    assertEquals("NOT_CALLED", empty.turns().getLast().prompt().source());
  }
}
