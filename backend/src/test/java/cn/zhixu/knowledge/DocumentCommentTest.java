package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.DocumentCommentService;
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
class DocumentCommentTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc mvc;
  @Autowired ContentService content;
  @Autowired DocumentCommentService comments;
  String owner, author, reader, outsider;
  long library, document, authorId, readerId;
  String route;
  static final String INBOX = "/api/comment-mentions";
  static final String BODY = "<b>此处按原样显示</b>";

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "comments_owner_" + suffix;
    author = "comments_author_" + suffix;
    reader = "comments_reader_" + suffix;
    outsider = "comments_outside_" + suffix;
    account(owner, "USER");
    authorId = account(author, "USER");
    readerId = account(reader, "USER");
    account(outsider, "ADMIN");
    library = content.createLibrary(owner, "评论测试库", "");
    content.member(owner, library, authorId, "EDITOR");
    content.member(owner, library, readerId, "READER");
    document = upload("评论测试.txt");
    content.transition(author, document, 0, "submit");
    content.transition(owner, document, 1, "approve");
    route = "/api/documents/" + document + "/comments";
  }

  private long upload(String name) {
    return content.upload(author, library, name, name.getBytes(StandardCharsets.UTF_8));
  }

  private long account(String username, String role) {
    jdbc.update(
        "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
            + " (?,'unused',?,?)",
        username,
        username,
        role);
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, username);
  }

  private MockHttpSession session() {
    var result = new MockHttpSession();
    result.setAttribute("accountVersion", 0L);
    return result;
  }

  private int failure(Runnable work) {
    return assertThrows(ApiException.class, work::run).status;
  }

  private DocumentCommentService.Notice notice() {
    return comments.inbox(reader, Long.MAX_VALUE).items().getFirst();
  }

  @Test
  void publishedDocumentReaderCanPostAndAuthorsAndTimeAreServerAssigned() throws Exception {
    String body = "{\"body\":\"" + BODY + "\"}";
    mvc.perform(
            post(route)
                .with(user(reader))
                .session(session())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isForbidden());
    Instant before = Instant.now().minusSeconds(1);
    mvc.perform(
            post(route)
                .with(user(reader))
                .session(session())
                .with(csrf())
                .contentType("application/json")
                .content(body))
        .andExpect(status().isCreated());
    mvc.perform(get(route).with(user(owner)).session(session()))
        .andExpect(status().isOk())
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
        .andExpect(jsonPath("$.items[0].author").value(reader))
        .andExpect(jsonPath("$.items[0].body").value(BODY));
    var comment = comments.list(owner, document, Long.MAX_VALUE).items().getFirst();
    assertTrue(
        comment.createdAt().isAfter(before)
            && comment.createdAt().isBefore(Instant.now().plusSeconds(1)));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE action='DOCUMENT_COMMENT_CREATED' AND"
                + " resource_id=?",
            Long.class,
            String.valueOf(comment.id())));
    long archived = library;
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", archived);
    assertEquals(BODY, comments.read(reader, document, comment.id()).body());
    assertEquals(409, failure(() -> comments.create(reader, document, BODY, List.of())));
  }

  @Test
  void ineligibleMentionRejectsEntireWriteAndDuplicateRecipientsAreConsolidated() {
    assertEquals(
        400, failure(() -> comments.create(author, document, BODY, List.of(reader, outsider))));
    assertEquals(400, failure(() -> comments.create(author, document, BODY, List.of(author))));
    assertTrue(comments.list(owner, document, Long.MAX_VALUE).items().isEmpty());
    assertTrue(comments.inbox(reader, Long.MAX_VALUE).items().isEmpty());
    long comment = comments.create(author, document, BODY, List.of(reader, reader));
    assertEquals(1, comments.inbox(reader, Long.MAX_VALUE).items().size());
    assertEquals(
        new DocumentCommentService.Target(document, comment),
        comments.openNotice(reader, notice().id()));
    assertTrue(comments.inbox(owner, Long.MAX_VALUE).items().isEmpty());
  }

  @Test
  void noticeResponseOmitsContentAndResolutionRevalidatesAfterRevocation() throws Exception {
    long id = comments.create(author, document, BODY, List.of(reader));
    long notice = notice().id();
    mvc.perform(get(INBOX).with(user(reader)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].id").value(notice))
        .andExpect(jsonPath("$.items[0].documentId").doesNotExist())
        .andExpect(jsonPath("$.items[0].commentId").doesNotExist())
        .andExpect(jsonPath("$.items[0].author").doesNotExist())
        .andExpect(jsonPath("$.items[0].body").doesNotExist());
    mvc.perform(get(INBOX + "/" + notice + "/target").with(user(owner)).session(session()))
        .andExpect(status().isNotFound());
    mvc.perform(get(INBOX + "/" + notice + "/target").with(user(reader)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.commentId").value(id));
    jdbc.update("DELETE FROM library_member WHERE library_id=? AND user_id=?", library, readerId);
    mvc.perform(get(INBOX).with(user(reader)).session(session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].id").value(notice))
        .andExpect(jsonPath("$.items[0].title").doesNotExist());
    mvc.perform(get(INBOX + "/" + notice + "/target").with(user(reader)).session(session()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.documentId").doesNotExist());
    mvc.perform(get(route + "/" + id).with(user(reader)).session(session()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.body").doesNotExist());
  }

  @Test
  void commentsAndMentionsRespectDraftAclAndSourcePermissions() {
    long draft = upload("未发布.txt");
    assertEquals(404, failure(() -> comments.create(author, draft, BODY, List.of())));
    assertEquals(404, failure(() -> comments.list(outsider, document, Long.MAX_VALUE)));
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    jdbc.update("INSERT INTO document_acl(document_id,user_id) VALUES (?,?)", document, authorId);
    assertEquals(400, failure(() -> comments.create(author, document, BODY, List.of(reader))));
    jdbc.update("INSERT INTO document_acl(document_id,user_id) VALUES (?,?)", document, readerId);
    long id = comments.create(author, document, BODY, List.of(reader));
    long source = content.createLibrary(owner, "来源库", "");
    content.member(owner, source, authorId, "EDITOR");
    jdbc.update(
        "INSERT INTO document_provenance_library(document_id,source_library_id) VALUES (?,?)",
        document,
        source);
    assertEquals(404, failure(() -> comments.read(reader, document, id)));
    assertEquals(404, failure(() -> comments.openNotice(reader, notice().id())));
    assertEquals(400, failure(() -> comments.create(author, document, BODY, List.of(reader))));
  }

  @Test
  void listUsesStableDocumentCursorAndSingleItemIsScopedToItsDocument() {
    for (int i = 0; i < 21; i++) comments.create(author, document, "comment " + i, List.of());
    var first = comments.list(reader, document, Long.MAX_VALUE);
    assertEquals(20, first.items().size());
    var second = comments.list(reader, document, first.nextBefore());
    assertEquals(1, second.items().size());
    assertNull(second.nextBefore());
    assertEquals("comment 0", second.items().getFirst().body());
    long different = upload("另一份已发布资料.txt");
    content.transition(author, different, 0, "submit");
    content.transition(owner, different, 1, "approve");
    assertEquals(
        404, failure(() -> comments.read(reader, different, second.items().getFirst().id())));
  }
}
