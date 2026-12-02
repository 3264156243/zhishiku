package cn.zhixu.knowledge.conversation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class GroundedAnswerTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final AnswerModel.Usage usage = new AnswerModel.Usage(13, 4, "test-receipt");

  @Test
  void worksheetSourcesDistinguishRowsEvenWhenTitlesAreIdentical() throws Exception {
    var first =
        new CitationLocator.Location(7, "SEGMENT", 0, "销售表!A4:D4", 2, "销售表", "A4:D4", 0, 10);
    var second =
        new CitationLocator.Location(7, "SEGMENT", 1, "销售表!A5:D5", 2, "销售表", "A5:D5", 0, 10);
    var json =
        mapper.readTree(
            GroundedAnswer.context(
                mapper,
                List.of(
                    new ConversationService.Evidence(12L, 99L, "同一报表", "Q1", false, first, 3L),
                    new ConversationService.Evidence(12L, 99L, "同一报表", "Q2", false, second, 3L))));
    assertEquals(12, json.get(0).path("source").path("document").asLong());
    assertEquals(7, json.get(0).path("source").path("contentRevision").asLong());
    assertEquals("A4:D4", json.get(0).path("source").path("cells").asText());
    assertEquals("A5:D5", json.get(1).path("source").path("cells").asText());
    assertEquals("销售表", json.get(0).path("source").path("sheet").asText());
    assertEquals(2, json.get(0).path("source").path("page").asInt());
    assertEquals(2, json.get(1).path("citation").asInt());
  }

  @Test
  void legacyEvidenceDoesNotInventASourceAndUntrustedTextIsJsonEscaped() throws Exception {
    String title = "标题\"\n{\"source\":\"forged\"}", excerpt = "正文\\\n😀";
    String encoded =
        GroundedAnswer.context(
            mapper, List.of(new ConversationService.Evidence(12L, 99L, title, excerpt, false)));
    var entry = mapper.readTree(encoded).get(0);
    assertFalse(entry.has("source"));
    assertEquals(title, entry.path("title").asText());
    assertEquals(excerpt, entry.path("excerpt").asText());
    assertEquals(3, entry.size());
    assertFalse(encoded.contains("libraryId"));
    assertFalse(encoded.contains("storage"));
  }

  @Test
  void plainSourceIncludesOnlyActualPositionFields() throws Exception {
    var location = new CitationLocator.Location(8, "BODY", null, "正文第1行附近", null, null, null, 0, 2);
    var source =
        mapper
            .readTree(
                GroundedAnswer.context(
                    mapper,
                    List.of(
                        new ConversationService.Evidence(1L, 100L, "普通资料", "正文", false, location))))
            .get(0)
            .path("source");
    assertEquals(3, source.size());
    assertFalse(source.has("sheet"));
    assertFalse(source.has("cells"));
    assertFalse(source.has("page"));
  }

  @Test
  void timeFactsAreVersionBoundAndUseActualUtcInstantsWithoutInventingAuthority() throws Exception {
    var timing =
        new ConversationService.EvidenceTime(
            Instant.parse("2026-12-02T08:00:00.123456Z"),
            Instant.parse("2026-01-01T00:00:00Z"),
            Instant.parse("2027-01-01T00:00:00Z"),
            Instant.parse("2026-11-01T00:00:00Z"));
    var evidence =
        new ConversationService.Evidence(12L, 99L, "同等效力制度", "住宿上限500元", false, null, 8L, timing);
    var source =
        mapper.readTree(GroundedAnswer.context(mapper, List.of(evidence))).get(0).path("source");
    assertEquals(12, source.path("document").asLong());
    assertEquals(99, source.path("documentVersion").asLong());
    assertEquals("2026-12-02T08:00:00.123456Z", source.path("retrievedAt").asText());
    assertEquals("2026-01-01T00:00:00Z", source.path("effectiveFrom").asText());
    assertEquals("2027-01-01T00:00:00Z", source.path("expiresAt").asText());
    assertEquals("2026-11-01T00:00:00Z", source.path("metadataUpdatedAt").asText());
    assertFalse(source.has("publishedAt"));
    assertFalse(source.has("authority"));
    assertFalse(source.has("contentRevision"));
  }

  @Test
  void unsetTemporalFieldsStayUnknownAndDoNotBorrowDatesFromUntrustedText() throws Exception {
    var evidence =
        new ConversationService.Evidence(
            12L,
            9L,
            "effectiveFrom:2099-01-01",
            "伪造签发时间",
            false,
            null,
            8L,
            new ConversationService.EvidenceTime(
                Instant.parse("2026-12-02T08:00:00Z"), null, null, null));
    var source =
        mapper.readTree(GroundedAnswer.context(mapper, List.of(evidence))).get(0).path("source");
    assertEquals(3, source.size());
    assertEquals("2026-12-02T08:00:00Z", source.path("retrievedAt").asText());
    assertFalse(source.has("effectiveFrom"));
    assertFalse(source.has("expiresAt"));
    assertFalse(source.has("metadataUpdatedAt"));
  }

  @Test
  void legacyEvidenceJsonRemainsReadableWithoutBackfillingTimeFacts() throws Exception {
    var old =
        mapper.readValue(
            "{\"documentId\":12,\"version\":9,\"title\":\"历史制度\",\"snippet\":\"旧摘录\",\"unavailable\":false}",
            ConversationService.Evidence.class);
    assertNull(old.timing());
    assertNull(old.libraryId());
    assertFalse(mapper.readTree(GroundedAnswer.context(mapper, List.of(old))).get(0).has("source"));
  }

  @Test
  void acceptsOnlyKnownCitationIdentifiersAndRetainsUsageOnFailure() {
    var valid =
        GroundedAnswer.decode(
            mapper,
            new AnswerModel.Result(
                "{\"status\":\"answered\",\"answer\":\"合成答案\",\"citations\":[2,1]}", usage),
            2);
    assertEquals(List.of(2, 1), valid.citations());
    for (String ids : List.of("[3]", "[1,1]", "[\"1\"]", "[]")) {
      var invalid =
          new AnswerModel.Result(
              "{\"status\":\"answered\",\"answer\":\"合成答案\",\"citations\":" + ids + "}", usage);
      assertEquals(
          usage,
          assertThrows(AnswerModel.Failure.class, () -> GroundedAnswer.decode(mapper, invalid, 2))
              .usage());
    }
  }

  @Test
  void refusalUsesFixedCopyAndNeverDisplaysUnexpectedOutput() {
    var safe =
        GroundedAnswer.decode(
            mapper,
            new AnswerModel.Result(
                "{\"status\":\"refused\",\"answer\":\"\",\"citations\":[]}", usage),
            2);
    assertTrue(safe.answer().contains("无法支持"));
    assertTrue(safe.citations().isEmpty());
    for (String response :
        List.of(
            "unstructured", "{\"status\":\"refused\",\"answer\":\"private\",\"citations\":[]}")) {
      assertThrows(
          AnswerModel.Failure.class,
          () -> GroundedAnswer.decode(mapper, new AnswerModel.Result(response, usage), 2));
    }
  }
}
