package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.notes.*;
import cn.zhixu.knowledge.search.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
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
class NoteSubmissionTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ContentRepository repository;
  @Autowired LibraryPermissionService permissions;
  @Autowired LibraryAccessRequestService accessRequests;
  @Autowired GovernanceService governance;
  @Autowired DocumentMetadataService metadata;
  @Autowired NoteService notes;
  @Autowired NoteOrganizationService organization;
  @Autowired NoteSubmissionService submissions;
  @Autowired ConversationNoteService conversion;
  @Autowired ConversationService conversations;
  @Autowired RevisionService revisions;
  @Autowired FulltextSearchService search;
  @Autowired PersonalSearchService personal;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  String owner, contributor, reader, admin;
  long sourceLibrary, targetLibrary, source, manual;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String address = connection.getMetaData().getURL();
      if (!address.startsWith("jdbc:h2:mem:")
          && !address.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Disposable test database required");
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "submission_owner_" + suffix;
    contributor = "submission_author_" + suffix;
    reader = "submission_reader_" + suffix;
    admin = "submission_admin_" + suffix;
    for (String user : List.of(owner, contributor, reader, admin))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          user,
          user,
          user.equals(admin) ? "ADMIN" : "USER");
    sourceLibrary = content.createLibrary(owner, "来源库", "");
    targetLibrary = content.createLibrary(owner, "沉淀库", "");
    content.member(owner, sourceLibrary, uid(contributor), "REVIEWER");
    content.member(owner, sourceLibrary, uid(reader), "READER", true);
    content.member(owner, targetLibrary, uid(contributor), "EDITOR", true);
    content.member(owner, targetLibrary, uid(reader), "READER", true);
    source = content.upload(owner, sourceLibrary, "差旅制度.txt", bytes("差旅来源保密文字"));
    content.transition(owner, source, 0, "submit");
    content.transition(contributor, source, 1, "approve");
    manual = notes.create(contributor, "手工沉淀", "企业笔记稀有词");
  }

  long uid(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  int failure(Runnable work) {
    return assertThrows(ApiException.class, work::run).status;
  }

  long derived() {
    var conversation = conversations.create(contributor, sourceLibrary, "转存");
    var detail =
        conversations.send(contributor, conversation.id(), 0, UUID.randomUUID().toString(), "差旅");
    var note = conversion.save(contributor, conversation.id(), detail.turns().getFirst().id(), 1);
    notes.update(contributor, note.id(), "派生笔记", "派生稀有秘密", 0);
    return note.id();
  }

  @Test
  void followUpContextDependenciesProtectConvertedNoteAndPublishedContribution() {
    long other = content.upload(owner, sourceLibrary, "住宿制度.txt", bytes("住宿报销标准"));
    content.transition(owner, other, 0, "submit");
    content.transition(contributor, other, 1, "approve");
    var conversation = conversations.create(contributor, sourceLibrary, "上下文来源转存");
    conversations.send(contributor, conversation.id(), 0, UUID.randomUUID().toString(), "差旅");
    var next =
        conversations.send(contributor, conversation.id(), 1, UUID.randomUUID().toString(), "住宿");
    assertEquals(other, next.turns().getLast().evidence().getFirst().documentId());
    var note = conversion.save(contributor, conversation.id(), next.turns().getLast().id(), 2);
    assertFalse(note.restricted());
    long contributed = publish(note.id(), note.version());
    sourceAcl(true, List.of(uid(owner)));
    assertTrue(notes.get(contributor, note.id()).restricted());
    assertEquals(404, failure(() -> repository.requireReadable(contributed, uid(reader))));
    assertEquals(2L, repository.document(other).version());
  }

  long publish(long note, long version) {
    long id = submissions.submit(contributor, note, version, targetLibrary).documentId();
    content.transition(owner, id, 1, "approve");
    return id;
  }

  void sourceAcl(boolean restricted, List<Long> users) {
    governance.access(owner, source, restricted, users, repository.metadata(source).version());
  }

  void bindWritingSource(long note, long document) {
    var material = repository.metadata(document);
    jdbc.update(
        "INSERT INTO note_writing_source(note_id,library_id,document_id,document_version)"
            + " VALUES (?,?,?,?)",
        note,
        material.libraryId(),
        document,
        material.version());
  }

  void assertHiddenEverywhere(long id) {
    assertEquals(404, failure(() -> content.read(reader, id)));
    assertEquals(404, failure(() -> revisions.list(reader, id)));
    assertEquals(404, failure(() -> revisions.preview(reader, id, 1)));
    assertEquals(404, failure(() -> submissions.origin(reader, id)));
    assertFalse(content.documents(reader, targetLibrary).stream().anyMatch(d -> d.id() == id));
    assertEquals(
        0, search.search(reader, "派生稀有秘密", targetLibrary, null, null, 1, 50, "exact").total());
    assertTrue(personal.favorites(reader).isEmpty());
    var output = new ByteArrayOutputStream();
    assertEquals(
        404,
        failure(
            () -> {
              try {
                governance.download(reader, id, (filename, length) -> output);
              } catch (java.io.IOException e) {
                throw new RuntimeException(e);
              }
            }));
    assertEquals(0, output.size());
  }

  @AfterEach
  void cleanup() {
    jdbc.update("DELETE FROM knowledge_conversation WHERE owner_id=?", uid(contributor));
    for (String actor : List.of(owner, contributor, reader, admin)) {
      jdbc.update(
          "DELETE FROM note_revision WHERE note_id IN (SELECT id FROM personal_note WHERE"
              + " owner_id=?)",
          uid(actor));
      jdbc.update("DELETE FROM personal_note WHERE owner_id=?", uid(actor));
    }
    for (long library : List.of(targetLibrary, sourceLibrary)) {
      for (String table :
          List.of(
              "document_metadata_history",
              "governance_todo_acknowledgement",
              "document_metadata",
              "document_search_chunk",
              "personal_document_favorite",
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
    }
    for (String actor : List.of(owner, contributor, reader, admin)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", actor);
      jdbc.update("DELETE FROM app_user WHERE username=?", actor);
    }
  }

  @Test
  void manualSnapshotUsesIndependentReviewAndDoesNotTrackLaterPrivateEdits() {
    var submitted = submissions.submit(contributor, manual, 0, targetLibrary);
    assertEquals("PENDING", submitted.status());
    assertEquals(
        403, failure(() -> content.transition(contributor, submitted.documentId(), 1, "approve")));
    assertEquals(404, failure(() -> content.read(reader, submitted.documentId())));
    notes.update(contributor, manual, "私有新标题", "私有新内容", 0);
    content.transition(owner, submitted.documentId(), 1, "approve");
    assertTrue(content.read(reader, submitted.documentId()).content().contains("企业笔记稀有词"));
    assertFalse(content.read(reader, submitted.documentId()).content().contains("私有新内容"));
    assertFalse(submissions.origin(reader, submitted.documentId()).sourceBound());
    assertEquals(1, submissions.list(contributor, manual).size());
  }

  @Test
  void sharedDirectPublishModeStillRequiresIndependentReviewForNoteDocumentsAndRevisions() {
    long libraryVersion =
        jdbc.queryForObject(
            "SELECT version FROM knowledge_library WHERE id=?", Long.class, targetLibrary);
    permissions.mode(owner, targetLibrary, "DIRECT_PUBLISH", libraryVersion);
    permissions.member(
        owner, targetLibrary, uid(contributor), List.of("READ", "EDIT", "PUBLISH", "REVIEW"));

    long document = submissions.submit(contributor, manual, 0, targetLibrary).documentId();
    assertTrue(content.read(contributor, document).noteSubmission());
    assertEquals(403, failure(() -> content.transition(contributor, document, 1, "approve")));
    content.transition(owner, document, 1, "reject", "请补充说明后再送审");
    var returned = submissions.list(contributor, manual).getFirst();
    assertEquals("DRAFT", returned.status());
    assertEquals("请补充说明后再送审", returned.reviewReason());
    assertEquals(403, failure(() -> content.transition(contributor, document, 2, "publish")));
    content.transition(contributor, document, 2, "submit");
    content.transition(owner, document, 3, "approve");
    assertEquals("PUBLISHED", submissions.list(contributor, manual).getFirst().status());

    long revision =
        revisions.create(contributor, document, 4, "补充版本.md", bytes("补充后的笔记正文"), "补充说明");
    assertEquals(
        403, failure(() -> revisions.transition(contributor, document, revision, 0, "publish")));
    revisions.transition(contributor, document, revision, 0, "submit");
    revisions.transition(owner, document, revision, 1, "approve");
    assertTrue(content.read(reader, document).content().contains("补充后的笔记正文"));

    long unrelated = content.upload(contributor, targetLibrary, "普通资料.md", bytes("独立资料内容"));
    assertFalse(content.read(contributor, unrelated).noteSubmission());
    content.transition(contributor, unrelated, 0, "publish");
    assertEquals("PUBLISHED", content.read(reader, unrelated).status());
  }

  @Test
  void targetsOnlyDiscloseVisibleActiveSharedLibrariesForReadableCurrentNote() {
    content.member(owner, targetLibrary, uid(contributor), "READER");
    var sourceTarget =
        submissions.targets(contributor, manual, 0).stream()
            .filter(target -> target.id() == targetLibrary)
            .findFirst()
            .orElseThrow();
    assertFalse(sourceTarget.canSubmit());
    assertFalse(sourceTarget.canRequestEdit());
    var entry = accessRequests.rotate(owner, targetLibrary, 0);
    var requestable =
        submissions.targets(contributor, manual, 0).stream()
            .filter(target -> target.id() == targetLibrary)
            .findFirst()
            .orElseThrow();
    assertTrue(requestable.canRequestEdit());
    assertEquals(403, failure(() -> submissions.submit(contributor, manual, 0, targetLibrary)));
    accessRequests.disable(owner, targetLibrary, entry.version());
    assertTrue(
        submissions.targets(contributor, manual, 0).stream()
            .noneMatch(target -> target.id() == targetLibrary && target.canRequestEdit()));
    assertEquals(404, failure(() -> submissions.targets(admin, manual, 0)));
    assertEquals(409, failure(() -> submissions.targets(contributor, manual, 1)));
    content.revoke(owner, targetLibrary, uid(contributor));
    assertTrue(
        submissions.targets(contributor, manual, 0).stream()
            .noneMatch(target -> target.id() == targetLibrary));
    long note = derived();
    sourceAcl(true, List.of(uid(owner)));
    assertEquals(404, failure(() -> submissions.targets(contributor, note, 1)));
  }

  @Test
  void ownershipWriteRoleArchiveAndVersionProtectSubmission() {
    assertEquals(404, failure(() -> submissions.submit(admin, manual, 0, targetLibrary)));
    assertEquals(404, failure(() -> submissions.submit(owner, manual, 0, targetLibrary)));
    assertEquals(409, failure(() -> submissions.submit(contributor, manual, 9, targetLibrary)));
    content.member(owner, targetLibrary, uid(contributor), "READER");
    assertEquals(403, failure(() -> submissions.submit(contributor, manual, 0, targetLibrary)));
    content.member(owner, targetLibrary, uid(contributor), "EDITOR");
    jdbc.update("UPDATE knowledge_library SET state='ARCHIVED' WHERE id=?", targetLibrary);
    assertEquals(409, failure(() -> submissions.submit(contributor, manual, 0, targetLibrary)));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM note_library_submission WHERE note_id=?", Long.class, manual));
  }

  @Test
  void repeatedAndConcurrentSubmissionsCreateOneDocumentAndChargeQuotaOnce() throws Exception {
    long before =
        jdbc.queryForObject(
            "SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, targetLibrary);
    var executor = Executors.newFixedThreadPool(2);
    try {
      var start = new CountDownLatch(1);
      Callable<Long> operation =
          () -> {
            start.await();
            return submissions.submit(contributor, manual, 0, targetLibrary).documentId();
          };
      var first = executor.submit(operation);
      var second = executor.submit(operation);
      start.countDown();
      long id = first.get(30, TimeUnit.SECONDS);
      assertEquals(id, second.get(30, TimeUnit.SECONDS));
      assertEquals(id, submissions.submit(contributor, manual, 0, targetLibrary).documentId());
      assertEquals(
          1,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM note_library_submission WHERE note_id=?", Long.class, manual));
      assertEquals(
          repository.metadata(id).byteSize(),
          jdbc.queryForObject(
                  "SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, targetLibrary)
              - before);
      assertEquals(
          1,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM audit_event WHERE actor=? AND"
                  + " action='NOTE_SUBMITTED_TO_LIBRARY'",
              Long.class,
              contributor));
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void auditFailureAndQuotaFailureRollbackDocumentSubmissionAndCapacity() {
    long before =
        jdbc.queryForObject(
            "SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, targetLibrary);
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(eq(contributor), eq("NOTE_SUBMITTED_TO_LIBRARY"), eq("DOCUMENT"), any());
    assertThrows(
        IllegalStateException.class,
        () -> submissions.submit(contributor, manual, 0, targetLibrary));
    assertEquals(
        before,
        jdbc.queryForObject(
            "SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, targetLibrary));
    assertTrue(submissions.list(contributor, manual).isEmpty());
    assertTrue(content.documents(contributor, targetLibrary).isEmpty());
    jdbc.update("UPDATE knowledge_library SET quota_bytes=1 WHERE id=?", targetLibrary);
    assertEquals(409, failure(() -> submissions.submit(contributor, manual, 0, targetLibrary)));
  }

  @Test
  void derivedAccessRequiresSourcesEvenForTargetReviewerAndReadEndpoints() {
    long note = derived();
    long id = publish(note, 1);
    assertTrue(submissions.origin(reader, id).sourceBound());
    content.member(owner, targetLibrary, uid(admin), "REVIEWER", true);
    assertEquals(404, failure(() -> content.read(admin, id)));
    personal.favorite(reader, id);
    content.revoke(owner, sourceLibrary, uid(reader));
    assertHiddenEverywhere(id);
    content.member(owner, sourceLibrary, uid(reader), "READER", true);
    assertEquals(id, content.read(reader, id).id());
  }

  @Test
  void sourceAclRevocationHidesSearchCountsSnippetsFavoritesAndExports() {
    long id = publish(derived(), 1);
    personal.favorite(reader, id);
    sourceAcl(true, List.of(uid(owner), uid(contributor)));
    assertHiddenEverywhere(id);
    assertEquals(404, failure(() -> content.read(contributor, id)));
  }

  @Test
  void timePassingExpiresSourcesWithoutAnyVersionMutation() {
    metadata.saveValidity(owner, source, null, Instant.now().plusSeconds(600), null, 2);
    long id = publish(derived(), 1);
    // Keep the observed version unchanged to exercise the temporal predicate itself.
    jdbc.update(
        "UPDATE document_metadata SET expires_at=? WHERE document_id=?",
        Timestamp.from(Instant.now().minusSeconds(1)),
        source);
    assertHiddenEverywhere(id);
  }

  @Test
  void scheduledReplacementAndDeeperGraphEditsCannotKeepOldDerivedContentReadable() {
    long next = content.upload(owner, sourceLibrary, "新版差旅.txt", bytes("下一版制度"));
    content.transition(owner, next, 0, "submit");
    content.transition(contributor, next, 1, "approve");
    metadata.saveValidity(owner, next, Instant.now().plusSeconds(600), null, null, 2);
    metadata.saveValidity(owner, source, null, null, next, 2);
    long id = publish(derived(), 1);
    assertTrue(
        jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_provenance_source WHERE document_id=? AND"
                    + " dependency_kind='SUCCESSOR'",
                Long.class,
                id)
            > 0);
    jdbc.update(
        "UPDATE document_metadata SET effective_from=? WHERE document_id=?",
        Timestamp.from(Instant.now().minusSeconds(1)),
        next);
    assertHiddenEverywhere(id);
    jdbc.update(
        "UPDATE document_metadata SET effective_from=? WHERE document_id=?",
        Timestamp.from(Instant.now().plusSeconds(600)),
        next);
    assertEquals(id, content.read(reader, id).id());
    metadata.saveMetadata(owner, next, "新版变化", "", "", repository.metadata(next).version());
    assertHiddenEverywhere(id);
  }

  @Test
  void deepReplacementGraphObservationsAndRecycledSourcesRemainRestricted() {
    long middle = content.upload(owner, sourceLibrary, "中间版.txt", bytes("已过期制度"));
    long future = content.upload(owner, sourceLibrary, "将来版.txt", bytes("将来制度"));
    for (long id : List.of(middle, future)) {
      content.transition(owner, id, 0, "submit");
      content.transition(contributor, id, 1, "approve");
    }
    metadata.saveValidity(owner, future, Instant.now().plusSeconds(600), null, null, 2);
    metadata.saveValidity(owner, middle, null, Instant.now().minusSeconds(60), future, 2);
    metadata.saveValidity(owner, source, null, null, middle, 2);
    long id = publish(derived(), 1);
    assertEquals(
        2,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_provenance_source WHERE document_id=? AND"
                + " dependency_kind='SUCCESSOR'",
            Long.class,
            id));
    metadata.saveMetadata(owner, future, "下游已变更", "", "", repository.metadata(future).version());
    assertHiddenEverywhere(id);
    governance.deleteDocument(owner, source, repository.metadata(source).version());
    assertEquals(404, failure(() -> content.read(contributor, id)));
  }

  @Test
  void deletionOfPrivateNotePreservesPublishedSourceBindingAndImmutableMarker() {
    long note = derived();
    long id = publish(note, 1);
    organization.deleteNote(contributor, note, 1);
    assertTrue(submissions.origin(reader, id).sourceBound());
    assertEquals(id, content.read(reader, id).id());
    content.revoke(owner, sourceLibrary, uid(reader));
    assertHiddenEverywhere(id);
  }

  @Test
  void descendantNotesAndLibraryCopiesRetainAllAncestorRequirements() {
    long first = publish(derived(), 1);
    var conversation = conversations.create(contributor, targetLibrary, "再整理");
    var detail =
        conversations.send(contributor, conversation.id(), 0, UUID.randomUUID().toString(), "派生");
    assertEquals(first, detail.turns().getFirst().evidence().getFirst().documentId());
    var next = conversion.save(contributor, conversation.id(), detail.turns().getFirst().id(), 1);
    long second = publish(next.id(), 0);
    assertTrue(
        jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_provenance_source WHERE document_id=?",
                Long.class,
                second)
            >= 2);
    content.revoke(owner, sourceLibrary, uid(reader));
    assertEquals(404, failure(() -> content.read(reader, second)));
    content.revoke(owner, sourceLibrary, uid(contributor));
    assertTrue(notes.get(contributor, next.id()).restricted());
    var updated = conversations.detail(contributor, conversation.id());
    assertTrue(updated.turns().getFirst().evidence().getFirst().unavailable());
  }

  @Test
  void revisionAndMarkdownDownloadsRetainProvenanceAcrossContentChanges() throws Exception {
    long id = publish(derived(), 1);
    long revision = revisions.create(contributor, id, 2, "改写.md", bytes("人工改写后的正文"), "修订");
    revisions.transition(contributor, id, revision, 0, "submit");
    revisions.transition(owner, id, revision, 1, "approve");
    assertTrue(submissions.origin(reader, id).sourceBound());
    content.revoke(owner, sourceLibrary, uid(reader));
    assertHiddenEverywhere(id);
  }

  @Test
  void writingSubmissionAndRevisionsRemainProtectedAfterPrivateNoteDeletion() {
    long note = notes.create(contributor, "写作来源笔记", "派生稀有秘密");
    bindWritingSource(note, source);
    assertTrue(notes.get(contributor, note).writingBound());
    assertTrue(
        submissions.targets(contributor, note, 0).stream()
            .anyMatch(target -> target.id() == targetLibrary && target.canSubmit()));

    content.member(owner, targetLibrary, uid(admin), "REVIEWER", true);
    var pending = submissions.submit(contributor, note, 0, targetLibrary);
    long id = pending.documentId();
    assertEquals("PENDING", pending.status());
    assertEquals(403, failure(() -> content.transition(contributor, id, 1, "approve")));
    assertEquals(404, failure(() -> content.transition(admin, id, 1, "approve")));
    content.transition(owner, id, 1, "approve");
    assertEquals(id, submissions.submit(contributor, note, 0, targetLibrary).documentId());
    var marker = submissions.origin(reader, id);
    assertTrue(marker.sourceBound());
    assertTrue(marker.writingBound());
    assertNull(marker.engine());
    assertTrue(marker.evidence().isEmpty());

    long revision = revisions.create(contributor, id, 2, "改写.md", bytes("派生稀有秘密经过编辑"), "修订");
    revisions.transition(contributor, id, revision, 0, "submit");
    revisions.transition(owner, id, revision, 1, "approve");
    organization.deleteNote(contributor, note, 0);
    assertTrue(submissions.origin(reader, id).writingBound());
    content.revoke(owner, sourceLibrary, uid(reader));
    assertHiddenEverywhere(id);
    content.member(owner, sourceLibrary, uid(reader), "READER", true);
    assertEquals(id, content.read(reader, id).id());
  }

  @Test
  void writingSubmissionFlattensAndDeduplicatesDirectAndInheritedVersions() {
    long first = publish(derived(), 1);
    long note = notes.create(contributor, "写作整合笔记", "派生稀有秘密");
    bindWritingSource(note, first);
    bindWritingSource(note, source);
    long second = publish(note, 0);
    assertEquals(
        List.of(source, first).stream().sorted().toList(),
        jdbc.queryForList(
            "SELECT source_document_id FROM document_provenance_source WHERE document_id=?"
                + " AND dependency_kind='REQUIRED' ORDER BY source_document_id",
            Long.class,
            second));
    assertEquals(
        2L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_provenance_library WHERE document_id=?",
            Long.class,
            second));
    assertEquals(second, submissions.submit(contributor, note, 0, targetLibrary).documentId());
    assertEquals(second, content.read(reader, second).id());
    content.revoke(owner, sourceLibrary, uid(reader));
    assertHiddenEverywhere(second);
    metadata.saveMetadata(owner, source, "来源变更", "", "", repository.metadata(source).version());
    assertEquals(404, failure(() -> content.read(contributor, second)));
    assertEquals(404, failure(() -> submissions.submit(contributor, note, 0, targetLibrary)));
  }

  @Test
  void csrfValidationAndPasswordStateApplyToNewRoutes() throws Exception {
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute(
        "accountVersion",
        jdbc.queryForObject(
            "SELECT auth_version FROM app_user WHERE username=?", Long.class, contributor));
    mvc.perform(
            post("/api/notes/" + manual + "/submissions")
                .with(user(contributor))
                .contentType("application/json")
                .session(session)
                .content("{\"version\":0,\"libraryId\":" + targetLibrary + "}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/notes/" + manual + "/submissions")
                .with(user(contributor))
                .with(csrf())
                .contentType("application/json")
                .session(session)
                .content("{\"version\":-1,\"libraryId\":0}"))
        .andExpect(status().isBadRequest());
    var targets =
        mvc.perform(
                get("/api/notes/" + manual + "/submission-targets")
                    .param("version", "0")
                    .with(user(contributor))
                    .session(session))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn()
            .getResponse();
    var rows = new ObjectMapper().readTree(targets.getContentAsByteArray());
    assertTrue(rows.isArray());
    int matches = 0;
    for (var row : rows) {
      if (row.path("id").asLong() != targetLibrary) continue;
      matches++;
      assertEquals(com.fasterxml.jackson.databind.node.BooleanNode.TRUE, row.get("canSubmit"));
    }
    assertEquals(1, matches);
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", contributor);
    assertEquals(403, failure(() -> submissions.submit(contributor, manual, 0, targetLibrary)));
  }
}
