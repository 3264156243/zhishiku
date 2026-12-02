package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.ReaderAnnotationService;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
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
class ReaderAnnotationTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc mvc;
  @Autowired ContentService content;
  @Autowired ReaderAnnotationService annotations;
  String owner, author, reader, admin, route;
  long library, document, readerId, adminId;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "ann_owner_" + suffix;
    author = "ann_author_" + suffix;
    reader = "ann_reader_" + suffix;
    admin = "ann_admin_" + suffix;
    account(owner, "USER");
    long authorId = account(author, "USER");
    readerId = account(reader, "USER");
    adminId = account(admin, "ADMIN");
    library = content.createLibrary(owner, "个人阅读批注测试", "");
    content.member(owner, library, authorId, "EDITOR");
    content.member(owner, library, readerId, "READER");
    document = published("批注原件.txt");
    route = "/api/documents/" + document + "/annotations";
  }

  long account(String name, String role) {
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " (?,'unused',?,?)",
        name,
        name,
        role);
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
  }

  long published(String name) {
    long id = content.upload(author, library, name, "原文摘录及后续段落".getBytes(StandardCharsets.UTF_8));
    content.transition(author, id, 0, "submit");
    content.transition(owner, id, 1, "approve");
    return id;
  }

  ReaderAnnotationService.Annotation create() {
    return annotations.create(
        reader, document, 1, "原文摘录", "第2页费用标准", 2, "<script>个人内容</script>", "YELLOW");
  }

  int failure(Runnable action) {
    return assertThrows(ApiException.class, action::run).status;
  }

  MockHttpSession session() {
    var value = new MockHttpSession();
    value.setAttribute("accountVersion", 0L);
    return value;
  }

  @Test
  void savesPlainTextPageAndRevisionWithoutAddingToSearch() {
    var note = create();
    assertEquals(2, note.page());
    assertEquals(1, note.contentRevision());
    assertFalse(note.historical());
    assertEquals("<script>个人内容</script>", note.body());
    assertEquals(note, annotations.read(reader, document, note.id()));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=? AND search_text LIKE ?",
            Long.class,
            document,
            "%个人内容%"));
    var events =
        jdbc.queryForList(
            "SELECT actor,action,resource_type,resource_id FROM audit_event WHERE"
                + " resource_type='DOCUMENT_ANNOTATION' AND resource_id=?",
            String.valueOf(note.id()));
    assertEquals(1, events.size());
    assertFalse(events.toString().contains("个人内容"));
  }

  @Test
  void ownerAndEvenAuthorizedAdministratorCannotReadAnotherPersonsAnnotation() {
    var note = create();
    content.member(owner, library, adminId, "REVIEWER");
    assertTrue(annotations.list(owner, document, Long.MAX_VALUE).items().isEmpty());
    assertTrue(annotations.list(admin, document, Long.MAX_VALUE).items().isEmpty());
    for (String actor : new String[] {owner, admin}) {
      assertEquals(404, failure(() -> annotations.read(actor, document, note.id())));
      assertEquals(
          404, failure(() -> annotations.update(actor, document, note.id(), 0, "stolen", "BLUE")));
      assertEquals(404, failure(() -> annotations.delete(actor, document, note.id(), 0)));
    }
  }

  @Test
  void otherDocumentAndNonmemberCannotUseAnnotationId() {
    var note = create();
    long other =
        content.upload(author, library, "另一原件.txt", "另一份独立原件正文".getBytes(StandardCharsets.UTF_8));
    content.transition(author, other, 0, "submit");
    content.transition(owner, other, 1, "approve");
    assertEquals(404, failure(() -> annotations.read(reader, other, note.id())));
    assertEquals(404, failure(() -> annotations.read(admin, document, note.id())));
    assertEquals(404, failure(() -> annotations.list(admin, document, Long.MAX_VALUE)));
  }

  @Test
  void updateAndDeleteUseOptimisticVersionAndPreserveOriginalAnchor() {
    var note = create();
    var changed = annotations.update(reader, document, note.id(), 0, "新内容", "GREEN");
    assertEquals(1, changed.version());
    assertEquals(note.quote(), changed.quote());
    assertEquals(note.page(), changed.page());
    assertEquals(
        409, failure(() -> annotations.update(reader, document, note.id(), 0, "旧窗口", "PINK")));
    assertEquals(409, failure(() -> annotations.delete(reader, document, note.id(), 0)));
    annotations.delete(reader, document, note.id(), 1);
    assertEquals(404, failure(() -> annotations.read(reader, document, note.id())));
  }

  @Test
  void revisionChangeMarksHistoryAndRejectsStaleCreateWithoutReanchoring() {
    var note = create();
    jdbc.update("UPDATE knowledge_document SET content_revision=2 WHERE id=?", document);
    var historical = annotations.read(reader, document, note.id());
    assertTrue(historical.historical());
    assertEquals(1, historical.contentRevision());
    assertEquals(409, failure(this::create));
    assertEquals(
        1, annotations.update(reader, document, note.id(), 0, "保留历史说明", "BLUE").contentRevision());
  }

  @Test
  void archivedLibrariesAllowReadButAllAnnotationWritesAreBlocked() {
    var note = create();
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", library);
    assertEquals(note.id(), annotations.read(reader, document, note.id()).id());
    assertEquals(409, failure(this::create));
    assertEquals(
        409, failure(() -> annotations.update(reader, document, note.id(), 0, "x", "BLUE")));
    assertEquals(409, failure(() -> annotations.delete(reader, document, note.id(), 0)));
  }

  @Test
  void documentSoftDeleteHidesButDoesNotDiscardPersonalNotes() {
    var note = create();
    jdbc.update(
        "UPDATE knowledge_document SET deleted_at=? WHERE id=?",
        Timestamp.from(Instant.now()),
        document);
    assertEquals(404, failure(() -> annotations.read(reader, document, note.id())));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM reader_annotation WHERE id=?", Integer.class, note.id()));
    jdbc.update("UPDATE knowledge_document SET deleted_at=NULL WHERE id=?", document);
    assertEquals(note.id(), annotations.read(reader, document, note.id()).id());
  }

  @Test
  void aclRevocationImmediatelyHidesAllReadsAndMutations() {
    var note = create();
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    assertEquals(404, failure(() -> annotations.list(reader, document, Long.MAX_VALUE)));
    assertEquals(404, failure(() -> annotations.read(reader, document, note.id())));
    assertEquals(
        404, failure(() -> annotations.update(reader, document, note.id(), 0, "x", "BLUE")));
    assertEquals(404, failure(() -> annotations.delete(reader, document, note.id(), 0)));
  }

  @Test
  void membershipAndSourceRevocationApplyToExistingPersonalNotes() {
    var note = create();
    long source = content.createLibrary(owner, "批注来源", "");
    jdbc.update(
        "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        document,
        source);
    assertEquals(404, failure(() -> annotations.read(reader, document, note.id())));
    jdbc.update("DELETE FROM document_provenance_library WHERE document_id=?", document);
    jdbc.update("DELETE FROM library_member WHERE library_id=? AND user_id=?", library, readerId);
    assertEquals(404, failure(() -> annotations.read(reader, document, note.id())));
  }

  @Test
  void expiredFutureAndUnpublishedMaterialDoNotExposePersonalNotes() {
    var note = create();
    jdbc.update(
        "UPDATE document_metadata SET expires_at=? WHERE document_id=?",
        Timestamp.from(Instant.now().minusSeconds(60)),
        document);
    assertEquals(404, failure(() -> annotations.read(reader, document, note.id())));
    jdbc.update(
        "UPDATE document_metadata SET expires_at=NULL,effective_from=? WHERE document_id=?",
        Timestamp.from(Instant.now().plusSeconds(3600)),
        document);
    assertEquals(404, failure(() -> annotations.read(reader, document, note.id())));
    jdbc.update("UPDATE document_metadata SET effective_from=NULL WHERE document_id=?", document);
    jdbc.update("UPDATE knowledge_document SET status='DRAFT' WHERE id=?", document);
    assertEquals(404, failure(() -> annotations.read(author, document, note.id())));
  }

  @Test
  void stableCursorDoesNotDuplicateOrExposeAnotherPersonsNotes() {
    for (int index = 0; index < 21; index++) create();
    var first = annotations.list(reader, document, Long.MAX_VALUE);
    assertEquals(20, first.items().size());
    assertNotNull(first.nextBefore());
    var second = annotations.list(reader, document, first.nextBefore());
    assertEquals(1, second.items().size());
    assertNull(second.nextBefore());
    assertTrue(
        first.items().stream().noneMatch(item -> item.id() == second.items().getFirst().id()));
    assertEquals(400, failure(() -> annotations.list(reader, document, 0)));
  }

  @Test
  void validatesLengthsColorsPagesAndRequiredQuote() {
    assertEquals(
        400, failure(() -> annotations.create(reader, document, 1, " ", "", null, "", "YELLOW")));
    assertEquals(
        400,
        failure(
            () ->
                annotations.create(reader, document, 1, "x".repeat(1201), "", null, "", "YELLOW")));
    assertEquals(
        400, failure(() -> annotations.create(reader, document, 1, "x", "", 0, "", "YELLOW")));
    assertEquals(
        400, failure(() -> annotations.create(reader, document, 1, "x", "", null, "", "red")));
    assertEquals(
        400,
        failure(
            () ->
                annotations.create(
                    reader, document, 1, "x", "", null, "x".repeat(2001), "YELLOW")));
  }

  @Test
  void httpWritesRequireCsrfAndJsonCannotAssignAnotherOwner() throws Exception {
    String body = "{\"contentRevision\":1,\"quote\":\"原文\",\"body\":\"纯文本\",\"color\":\"BLUE\"}";
    mvc.perform(
            post(route)
                .with(user(reader))
                .session(session())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(route)
                .with(user(reader))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.contentRevision").value(1));
    mvc.perform(get(route).with(user(owner)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items").isEmpty())
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
    mvc.perform(get(route).with(user(reader)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].body").value("纯文本"));
    long id = annotations.list(reader, document, Long.MAX_VALUE).items().getFirst().id();
    mvc.perform(
            put(route + "/" + id)
                .with(user(reader))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content("{\"body\":\"缺少版本\",\"color\":\"BLUE\"}"))
        .andExpect(status().isBadRequest());
  }
}
