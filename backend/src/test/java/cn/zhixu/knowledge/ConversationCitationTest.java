package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.*;
import cn.zhixu.knowledge.conversation.*;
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
class ConversationCitationTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired DocumentMetadataService metadata;
  @Autowired ConversationService service;
  @Autowired MockMvc mvc;
  @MockitoSpyBean AuditService audit;
  @MockitoSpyBean AnswerModel model;
  @MockitoSpyBean cn.zhixu.knowledge.model.ModelConfigurationService configurations;
  @Autowired ConversationFeedbackService feedback;
  String owner, reader, outsider;
  long library, document;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      if (!url.startsWith("jdbc:h2:mem:")
          && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException("Disposable database only");
    }
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "chat_owner_" + suffix;
    reader = "chat_reader_" + suffix;
    outsider = "chat_admin_" + suffix;
    for (String name : List.of(owner, reader, outsider))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          name,
          name,
          name.equals(outsider) ? "ADMIN" : "USER");
    library = content.createLibrary(owner, "问答授权库", "");
    content.member(owner, library, uid(reader), "REVIEWER");
    document =
        content.upload(owner, library, "差旅制度.txt", "差旅报销机密正文".getBytes(StandardCharsets.UTF_8));
    content.transition(owner, document, 0, "submit");
    content.transition(reader, document, 1, "approve");
  }

  long uid(String actor) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, actor);
  }

  long create() {
    return service.create(owner, library, "差旅咨询").id();
  }

  ConversationService.Detail send(long id, long version, String question) {
    return service.send(owner, id, version, UUID.randomUUID().toString(), question);
  }

  int failure(Runnable r) {
    return assertThrows(ApiException.class, r::run).status;
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM knowledge_conversation WHERE library_id=?", library);
    for (String table :
        List.of(
            "document_provenance_source",
            "document_provenance_library",
            "note_library_submission",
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
    for (String actor : List.of(owner, reader, outsider)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", actor);
      jdbc.update("DELETE FROM app_user WHERE username=?", actor);
    }
  }

  long publish(String filename, String body) {
    long id = content.upload(owner, library, filename, body.getBytes(StandardCharsets.UTF_8));
    content.transition(owner, id, 0, "submit");
    content.transition(reader, id, 1, "approve");
    return id;
  }

  ConversationService.Turn last(ConversationService.Detail d) {
    return d.turns().getLast();
  }

  @Autowired com.fasterxml.jackson.databind.ObjectMapper mapper;
  @Autowired cn.zhixu.knowledge.search.SearchIndexRepository index;
  @Autowired CitationLocator locator;
  @Autowired ContentRepository repository;

  @Test
  void ocrLabelCanUseTheFollowingValueOnlyOnTheSamePage() {
    jdbc.update(
        "UPDATE knowledge_document SET locations_json=? WHERE id=?",
        """
        [{"label":"第1页 · 第1行","text":"办公地址：","page":1,"confidence":0.96},
         {"label":"第1页 · 第2行","text":"青云路88号","page":1,"confidence":0.96},
         {"label":"第1页 · 第3行","text":"合同期限：","page":1,"confidence":0.96},
         {"label":"第2页 · 第1行","text":"跨页无关值","page":2,"confidence":0.96}]
        """,
        document);
    var source = repository.document(document);
    var value = locator.followingOcrValue(source, locator.capture(source, "办公地址"));
    assertNotNull(value);
    assertEquals("青云路88号", value.quote());
    assertEquals(1, value.location().segmentIndex());
    assertTrue(locator.matches(source, value.location(), value.quote()));
    assertNull(locator.followingOcrValue(source, locator.capture(source, "合同期限")));
  }

  void locations(String json) {
    jdbc.update("UPDATE knowledge_document SET locations_json=? WHERE id=?", json, document);
  }

  void longWorksheet() throws Exception {
    String row = "A4=2026 | B4=Q1 | C4=差旅" + "业务备注".repeat(180) + " | D4=12,500.50万元〔上方D3=收入〕";
    locations(
        mapper.writeValueAsString(
            List.of(
                Map.of(
                    "text",
                    row,
                    "label",
                    "销售表!A4:D4",
                    "sheet",
                    "销售表",
                    "cell",
                    "A4:D4",
                    "page",
                    2))));
  }

  ConversationService.Prepared prepareWorksheet() {
    doReturn(false).when(model).simulated();
    return service.prepareForCredential(
        owner, create(), 0, UUID.randomUUID().toString(), "差旅", null);
  }

  @Test
  void realModelRequestReceivesSameRowContextWithIndependentCitations() throws Exception {
    longWorksheet();
    var prepared = prepareWorksheet();
    var sources = WorksheetContextProbe.evidence(prepared);
    assertTrue(sources.size() > 1);
    assertTrue(sources.stream().anyMatch(e -> e.snippet().contains("12,500.50万元")));
    for (var evidence : sources) {
      assertEquals("A4:D4", evidence.location().cell());
      assertTrue(
          locator.matches(repository.document(document), evidence.location(), evidence.snippet()));
    }
    var request = org.mockito.ArgumentCaptor.forClass(AnswerModel.Request.class);
    doReturn(new AnswerModel.Result("合成测试回答", null, List.of(1, 2)))
        .when(model)
        .complete(anyString(), any(AnswerModel.Request.class));
    var generated = service.generateWeb(owner, prepared);
    verify(model).complete(anyString(), request.capture());
    assertEquals(sources, request.getValue().evidence());
    assertTrue(request.getValue().businessPrompt().contains("\"contentRevision\""));
    var detail = service.commitWeb(owner, prepared, generated, () -> {});
    var turn = last(detail);
    for (int i = 0; i < turn.evidence().size(); i++)
      assertNotNull(service.citation(owner, detail.conversation().id(), turn.id(), i));
  }

  @Test
  void expandedEvidenceConsumesTheExistingContextBudget() throws Exception {
    longWorksheet();
    var wide = prepareWorksheet();
    String encoded = WorksheetContextProbe.encoded(wide);
    int fullSize = encoded.codePointCount(0, encoded.length());
    var snapshot = configurations.snapshot(owner);
    int budget = fullSize - 1;
    doReturn(
            new cn.zhixu.knowledge.model.ModelConfigurationService.Snapshot(
                snapshot.source(),
                snapshot.revision(),
                new cn.zhixu.knowledge.model.ModelConfigurationService.Parameters(
                    3,
                    snapshot.parameters().searchMode(),
                    snapshot.parameters().temperature(),
                    budget),
                snapshot.fingerprint()))
        .when(configurations)
        .snapshot(owner);
    var limited = prepareWorksheet();
    assertTrue(
        WorksheetContextProbe.evidence(limited).size()
            < WorksheetContextProbe.evidence(wide).size());
    String limitedEncoded = WorksheetContextProbe.encoded(limited);
    assertTrue(limitedEncoded.codePointCount(0, limitedEncoded.length()) <= budget);
    assertFalse(WorksheetContextProbe.evidence(limited).isEmpty());
  }

  @Test
  void revocationAfterExpansionBlocksGenerationAuthorizationAndCommit() throws Exception {
    longWorksheet();
    var prepared = prepareWorksheet();
    assertTrue(WorksheetContextProbe.evidence(prepared).size() > 1);
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    assertEquals(404, failure(() -> service.verifyCredentialSources(owner, prepared)));
    assertEquals(
        404,
        failure(
            () ->
                service.commitWeb(
                    owner, prepared, new AnswerModel.Result("不得保存", null, List.of(1)), () -> {})));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM conversation_turn WHERE conversation_id=?",
            Integer.class,
            WorksheetContextProbe.conversationId(prepared)));
    verify(model, never()).complete(anyString(), any());
  }

  @Test
  void revisionAfterExpansionRejectsOldContextAndCitationCommit() throws Exception {
    longWorksheet();
    var prepared = prepareWorksheet();
    assertTrue(WorksheetContextProbe.evidence(prepared).size() > 1);
    jdbc.update(
        "UPDATE knowledge_document SET version=version+1,content_revision=content_revision+1 WHERE"
            + " id=?",
        document);
    assertEquals(409, failure(() -> service.verifyCredentialSources(owner, prepared)));
    assertEquals(
        409,
        failure(
            () ->
                service.commitWeb(
                    owner,
                    prepared,
                    new AnswerModel.Result("旧版本不得保存", null, List.of(1)),
                    () -> {})));
    verify(model, never()).complete(anyString(), any());
  }

  @Test
  void plainTextQuoteUsesExactUnicodeBoundariesAndContentRevision() {
    String body = "前言😀".repeat(90) + "差旅报销标准😀" + "后文🌏".repeat(100);
    long source = publish("长文本.txt", body);
    long id = create();
    var turn = last(send(id, 0, "差旅报销标准"));
    var evidence =
        turn.evidence().stream().filter(e -> e.documentId() == source).findFirst().orElseThrow();
    var location = evidence.location();
    assertEquals("BODY", location.kind());
    assertEquals(1, location.contentRevision());
    assertEquals(body.substring(location.start(), location.end()), evidence.snippet());
    assertTrue(evidence.snippet().contains("差旅报销标准😀"));
    assertTrue(evidence.snippet().codePointCount(0, evidence.snippet().length()) <= 240);
    assertFalse(Character.isLowSurrogate(evidence.snippet().charAt(0)));
    var citation = service.citation(owner, id, turn.id(), turn.evidence().indexOf(evidence));
    assertEquals(source, citation.document().id());
    assertEquals(location, citation.location());
  }

  @Test
  void pdfPageSnapshotPointsToTheMatchedSegment() {
    locations(
        "[{\"label\":\"第1页\",\"text\":\"公司介绍\",\"page\":1},{\"label\":\"第3页\",\"text\":\"差旅报销机密正文\",\"page\":3}]");
    long id = create();
    var turn = last(send(id, 0, "差旅"));
    var location = turn.evidence().getFirst().location();
    assertEquals("SEGMENT", location.kind());
    assertEquals(1, location.segmentIndex());
    assertEquals(3, location.page());
    assertEquals("第3页", location.label());
    assertEquals(location, service.citation(owner, id, turn.id(), 0).location());
  }

  @Test
  void spreadsheetSheetAndCellRangeAreCapturedVerbatim() {
    locations(
        "[{\"label\":\"销售表!A2:B2\",\"text\":\"A2=差旅 |"
            + " B2=500\",\"sheet\":\"销售表\",\"cell\":\"A2:B2\"}]");
    long id = create();
    var turn = last(send(id, 0, "差旅"));
    var location = service.citation(owner, id, turn.id(), 0).location();
    assertEquals("销售表", location.sheet());
    assertEquals("A2:B2", location.cell());
    assertNull(location.page());
  }

  @Test
  void wordParagraphAndTableLabelsStaySourceLabels() {
    for (String label : List.of("正文段落4", "正文块5 表格R1C2")) {
      locations("[{\"label\":\"" + label + "\",\"text\":\"差旅报销机密正文\",\"cell\":\"R1C2\"}]");
      long id = create();
      var turn = last(send(id, 0, "差旅"));
      var citation = service.citation(owner, id, turn.id(), 0);
      assertEquals(label, citation.location().label());
      assertNull(citation.location().page());
    }
  }

  @Test
  void titleOnlyMatchDoesNotInventBodyLocation() {
    long source = publish("航海专用标题.txt", "此正文仅有其他内容");
    long id = create();
    var turn = last(send(id, 0, "航海专用标题"));
    assertNull(turn.evidence().getFirst().location());
    var citation = service.citation(owner, id, turn.id(), 0);
    assertEquals(source, citation.document().id());
    assertNull(citation.location());
  }

  @Test
  void legacyEvidenceWithoutLocationRemainsReadableWithoutBackfilling() throws Exception {
    long id = create();
    var turn = last(send(id, 0, "差旅"));
    var evidence = turn.evidence().getFirst();
    String legacy =
        mapper.writeValueAsString(
            List.of(
                Map.of(
                    "documentId",
                    document,
                    "version",
                    evidence.version(),
                    "title",
                    evidence.title(),
                    "snippet",
                    evidence.snippet(),
                    "unavailable",
                    false)));
    jdbc.update("UPDATE conversation_turn SET evidence_json=? WHERE id=?", legacy, turn.id());
    assertNull(service.citation(owner, id, turn.id(), 0).location());
    assertEquals(
        legacy,
        jdbc.queryForObject(
            "SELECT evidence_json FROM conversation_turn WHERE id=?", String.class, turn.id()));
  }

  @Test
  void citationEndpointChecksOwnerConversationTurnAndIndex() throws Exception {
    long id = create();
    var turn = last(send(id, 0, "差旅"));
    assertEquals(404, failure(() -> service.citation(reader, id, turn.id(), 0)));
    assertEquals(404, failure(() -> service.citation(outsider, id, turn.id(), 0)));
    assertEquals(404, failure(() -> service.citation(owner, create(), turn.id(), 0)));
    assertEquals(404, failure(() -> service.citation(owner, id, turn.id(), 3)));
    assertEquals(400, failure(() -> service.citation(owner, id, turn.id(), -1)));
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    mvc.perform(
            get("/api/conversations/{id}/turns/{turn}/citations/0", id, turn.id())
                .session(session)
                .with(user(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.location.kind").value("BODY"));
    mvc.perform(get("/api/conversations/{id}/turns/{turn}/citations/0", id, turn.id()))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void revokedSourceMasksLocatorAndDeniesDirectCitation() {
    long id = create();
    var turn = last(send(id, 0, "差旅"));
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    var evidence = last(service.detail(owner, id)).evidence().getFirst();
    assertTrue(evidence.unavailable());
    assertNull(evidence.location());
    assertEquals(404, failure(() -> service.citation(owner, id, turn.id(), 0)));
  }

  @Test
  void changedSourceVersionDeniesNavigationToNewRevision() {
    long id = create();
    var turn = last(send(id, 0, "差旅"));
    jdbc.update(
        "UPDATE knowledge_document SET version=version+1,content_revision=content_revision+1 WHERE"
            + " id=?",
        document);
    assertEquals(404, failure(() -> service.citation(owner, id, turn.id(), 0)));
  }

  @Test
  void expiredOrSupersededSourceCannotBeOpenedThroughCitation() {
    long id = create();
    var turn = last(send(id, 0, "差旅"));
    jdbc.update(
        "UPDATE document_metadata SET expires_at=? WHERE document_id=?",
        java.sql.Timestamp.from(Instant.now().minusSeconds(10)),
        document);
    assertEquals(404, failure(() -> service.citation(owner, id, turn.id(), 0)));
    jdbc.update("UPDATE document_metadata SET expires_at=NULL WHERE document_id=?", document);
    long successor = publish("替代差旅.txt", "差旅新标准");
    jdbc.update(
        "UPDATE document_metadata SET replacement_document_id=? WHERE document_id=?",
        successor,
        document);
    assertEquals(404, failure(() -> service.citation(owner, id, turn.id(), 0)));
  }

  @Test
  void remainingAuthorizedCitationCanBeReadWhenAnotherSourceIsUnavailable() {
    publish("另一份差旅.txt", "差旅其他内容");
    long id = create();
    var turn = last(send(id, 0, "差旅"));
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    int readable = turn.evidence().getFirst().documentId() == document ? 1 : 0;
    assertNotNull(service.citation(owner, id, turn.id(), readable).location());
  }

  @Test
  void corruptedLocatorOrSourceTextFailsClosed() throws Exception {
    long id = create();
    var turn = last(send(id, 0, "差旅"));
    var tree =
        mapper.readTree(
            jdbc.queryForObject(
                "SELECT evidence_json FROM conversation_turn WHERE id=?", String.class, turn.id()));
    ((com.fasterxml.jackson.databind.node.ObjectNode) tree.get(0).get("location"))
        .put("end", 100000);
    jdbc.update(
        "UPDATE conversation_turn SET evidence_json=? WHERE id=?",
        mapper.writeValueAsString(tree),
        turn.id());
    assertEquals(409, failure(() -> service.citation(owner, id, turn.id(), 0)));
    jdbc.update("UPDATE knowledge_document SET content='正文已损坏' WHERE id=?", document);
    assertEquals(409, failure(() -> service.citation(owner, id, turn.id(), 0)));
  }

  @Test
  void archiveAllowsReadingWhileDisabledOrPasswordResetAccountIsDenied() {
    long id = create();
    var turn = last(send(id, 0, "差旅"));
    service.update(owner, id, 1, "差旅咨询", "ARCHIVED");
    assertNotNull(service.citation(owner, id, turn.id(), 0));
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", owner);
    assertEquals(403, failure(() -> service.citation(owner, id, turn.id(), 0)));
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE username=?", owner);
    assertEquals(401, failure(() -> service.citation(owner, id, turn.id(), 0)));
  }

  @Test
  void exportIncludesAuthorizedLocationAndRedactsItAfterRevocation() throws Exception {
    locations("[{\"label\":\"受控第3页\",\"text\":\"差旅报销机密正文\",\"page\":3}]");
    long id = create();
    send(id, 0, "差旅");
    var output = new ByteArrayOutputStream();
    service.export(owner, id, 1, (filename, length) -> output);
    assertTrue(output.toString(StandardCharsets.UTF_8).contains("受控第3页"));
    jdbc.update("UPDATE knowledge_document SET restricted=TRUE WHERE id=?", document);
    output.reset();
    service.export(owner, id, 1, (filename, length) -> output);
    assertFalse(output.toString(StandardCharsets.UTF_8).contains("受控第3页"));
  }
}
