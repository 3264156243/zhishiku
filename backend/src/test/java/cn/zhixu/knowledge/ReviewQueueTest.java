package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.GovernanceService;
import cn.zhixu.knowledge.content.ReviewQueue;
import cn.zhixu.knowledge.content.RevisionService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@Transactional
class ReviewQueueTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired GovernanceService governance;
  @Autowired RevisionService revisions;
  @Autowired ReviewQueue queue;
  private String owner, author, reviewer, outsider;
  private long library, document;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "qa_owner_" + suffix;
    author = "qa_author_" + suffix;
    reviewer = "qa_reviewer_" + suffix;
    outsider = "qa_admin_" + suffix;
    for (String login : List.of(owner, author, reviewer, outsider))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role)"
              + " VALUES (?,'unused',?,?)",
          login,
          login,
          login.equals(outsider) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "审核测试库", "");
    content.member(owner, library, id(author), "EDITOR");
    content.member(owner, library, id(reviewer), "REVIEWER");
    document = upload("送审");
  }

  private long id(String name) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, name);
  }

  private long upload(String title) {
    return content.upload(author, library, title + ".txt", title.getBytes(StandardCharsets.UTF_8));
  }

  private List<ReviewQueue.Entry> items(String actor, String view) {
    return queue.list(actor, view, Long.MAX_VALUE).items();
  }

  @Test
  void initialReviewQueueHonorsCurrentRoleAndDocumentAcl() {
    assertEquals(List.of(owner, reviewer), queue.guidance(author, document, 0).reviewers());
    content.transition(author, document, 0, "submit");
    assertEquals(document, items(reviewer, "incoming").getFirst().documentId());
    assertEquals(document, items(author, "mine").getFirst().documentId());
    assertTrue(items(author, "incoming").isEmpty());
    assertTrue(items(outsider, "incoming").isEmpty());
    governance.access(owner, document, true, List.of(id(author), id(reviewer)), 1);
    assertTrue(items(owner, "incoming").isEmpty());
    assertEquals(List.of(reviewer), queue.guidance(author, document, 0).reviewers());
    content.revoke(owner, library, id(reviewer));
    assertTrue(items(reviewer, "incoming").isEmpty());
    assertTrue(queue.guidance(author, document, 0).reviewers().isEmpty());
  }

  @Test
  void validReturnReasonIsVisibleToSubmitterAndClearsOnResubmission() {
    content.transition(author, document, 0, "submit");
    assertEquals(
        400,
        assertThrows(
                ApiException.class, () -> content.transition(reviewer, document, 1, "reject", " "))
            .status);
    content.transition(reviewer, document, 1, "reject", "  请修正编号  ");
    assertEquals("请修正编号", items(author, "mine").getFirst().reason());
    assertEquals("请修正编号", queue.guidance(author, document, 0).reason());
    assertEquals(
        404, assertThrows(ApiException.class, () -> queue.guidance(reviewer, document, 0)).status);
    assertTrue(items(reviewer, "incoming").isEmpty());
    assertEquals(
        409,
        assertThrows(
                ApiException.class,
                () -> content.transition(reviewer, document, 1, "reject", "旧请求"))
            .status);
    content.transition(author, document, 2, "submit");
    assertNull(items(author, "mine").getFirst().reason());
    content.transition(owner, document, 3, "approve");
    assertTrue(items(author, "mine").isEmpty());
  }

  @Test
  void revisionsUseTheSameQueueButKeepPublishedContentAvailable() {
    content.transition(author, document, 0, "submit");
    content.transition(owner, document, 1, "approve");
    long revision =
        revisions.create(
            author, document, 2, "新版本.txt", "新版本正文".getBytes(StandardCharsets.UTF_8), "新版说明");
    revisions.transition(author, document, revision, 0, "submit");
    var pending = items(reviewer, "incoming").getFirst();
    assertEquals(revision, pending.revision());
    assertEquals("送审", content.read(owner, document).content());
    revisions.transition(reviewer, document, revision, 1, "reject", "修订需核对");
    assertEquals("修订需核对", queue.guidance(author, document, revision).reason());
    assertEquals(revision, items(author, "mine").getFirst().revision());
    assertEquals("送审", content.read(owner, document).content());
  }

  @Test
  void pendingItemsUseBoundedStableCursor() {
    content.transition(author, document, 0, "submit");
    for (int n = 0; n < 21; n++) content.transition(author, upload("送审" + n), 0, "submit");
    var first = queue.list(reviewer, "incoming", Long.MAX_VALUE);
    var second = queue.list(reviewer, "incoming", first.nextBefore());
    assertEquals(20, first.items().size());
    assertEquals(2, second.items().size());
    assertEquals(document, second.items().getLast().documentId());
    assertNull(second.nextBefore());
  }
}
