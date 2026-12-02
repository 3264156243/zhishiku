package cn.zhixu.knowledge.conversation;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.content.ContentRepository.Document;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class CitationPartitionTest {
  final ObjectMapper mapper = new ObjectMapper();
  final CitationLocator locator = new CitationLocator(mapper);

  Document document(String body, String locations) {
    return new Document(
        1,
        1,
        1,
        "切分样本",
        "样本.md",
        body,
        "PUBLISHED",
        2,
        body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
        "fixture",
        false,
        null,
        "READY",
        "text/plain",
        locations,
        "[]",
        "unused",
        7,
        false);
  }

  List<CitationLocator.Capture> split(String body) {
    var document = document(body, "[]");
    var result = locator.partition(document, 513);
    for (var capture : result) {
      assertTrue(locator.matches(document, capture.location(), capture.quote()));
      assertTrue(capture.quote().codePointCount(0, capture.quote().length()) <= 240);
      assertFalse(Character.isLowSurrogate(capture.quote().charAt(0)));
      assertFalse(Character.isHighSurrogate(capture.quote().charAt(capture.quote().length() - 1)));
    }
    assertEquals(
        body,
        result.stream()
            .map(CitationLocator.Capture::quote)
            .collect(java.util.stream.Collectors.joining()));
    return result;
  }

  @Test
  void spreadsheetDisplayUnitsAndSourceRowSurviveCaptureAndPartition() throws Exception {
    String text = "A4=2026 | B4=Q1 | C4=12,500.50万元〔上方C3=收入（万元）〕 | D4=12.5%";
    String locations =
        mapper.writeValueAsString(
            List.of(
                java.util.Map.of(
                    "text",
                    text,
                    "label",
                    "销售表!A4:J4",
                    "page",
                    2,
                    "sheet",
                    "销售表",
                    "cell",
                    "A4:J4")));
    var source = document(text, locations);
    var capture = locator.capture(source, "收入");
    assertNotNull(capture);
    assertEquals("销售表", capture.location().sheet());
    assertEquals("A4:J4", capture.location().cell());
    assertEquals(2, capture.location().page());
    assertTrue(capture.quote().contains("12,500.50万元"));
    assertTrue(locator.matches(source, capture.location(), capture.quote()));
    for (var part : locator.partition(source, 20)) {
      assertEquals("销售表", part.location().sheet());
      assertEquals("A4:J4", part.location().cell());
      assertTrue(locator.matches(source, part.location(), part.quote()));
    }
  }

  @Test
  void worksheetHeaderDoesNotShadowTheMatchingDataRow() throws Exception {
    var header =
        java.util.Map.of(
            "text",
            "C3=收入（万元） | D3=利润率",
            "label",
            "销售表!A3:J3",
            "sheet",
            "销售表",
            "cell",
            "A3:J3",
            "page",
            2);
    var data =
        java.util.Map.of(
            "text",
            "A4=2026 | B4=Q1 | C4=12,500.50万元〔上方C3=收入（万元）〕 | D4=12.5%",
            "label",
            "销售表!A4:J4",
            "sheet",
            "销售表",
            "cell",
            "A4:J4",
            "page",
            2);
    var source = document("报表", mapper.writeValueAsString(List.of(header, data)));
    var capture = locator.capture(source, "收入");
    assertNotNull(capture);
    assertEquals("A4:J4", capture.location().cell());
    assertTrue(capture.quote().contains("12,500.50万元"));
    assertTrue(locator.matches(source, capture.location(), capture.quote()));
  }

  @Test
  void worksheetNameMatchCanLocateItsValueRowWithoutDiscardingMetadata() throws Exception {
    var header =
        java.util.Map.of(
            "text", "C3=收入（万元）", "label", "销售表!A3:J3", "sheet", "销售表", "cell", "A3:J3", "page", 2);
    var data =
        java.util.Map.of(
            "text",
            "A4=2026 | B4=Q1 | C4=12,500.50万元",
            "label",
            "销售表!A4:J4",
            "sheet",
            "销售表",
            "cell",
            "A4:J4",
            "page",
            2);
    var source = document("报表", mapper.writeValueAsString(List.of(header, data)));
    var capture = locator.capture(source, "销售表");
    assertNotNull(capture);
    assertEquals("A4:J4", capture.location().cell());
    assertEquals("销售表", capture.location().sheet());
    assertTrue(capture.quote().contains("12,500.50万元"));
    assertTrue(locator.matches(source, capture.location(), capture.quote()));
  }

  @Test
  void markdownTitlesStartASeparateSectionEvenBelowTheSoftMinimum() {
    String first = "# 报销办法\n短说明。\n", second = "## 住宿凭证\n电子发票。\n";
    var result = split(first + second);
    assertEquals(
        List.of(first, second), result.stream().map(CitationLocator.Capture::quote).toList());
  }

  @Test
  void setextTitlesStayWithTheirOwnBody() {
    String first = "前言\n短说明\n\n", second = "住宿管理\n=====\n凭证说明。\n";
    var result = split(first + second);
    assertEquals(first, result.getFirst().quote());
    assertEquals(second, result.getLast().quote());
  }

  @Test
  void chineseChaptersAndOutlineTitlesKeepBoundaries() {
    var result = split("第一章 总则\n短文\n一、 适用范围\n短文\n1.2 报销凭证\n短文");
    assertEquals(3, result.size());
    assertTrue(result.get(1).quote().startsWith("一、"));
    assertTrue(result.get(2).quote().startsWith("1.2"));
  }

  @Test
  void paragraphBoundaryHasPriorityOverLaterSentenceEnds() {
    String paragraph = "企".repeat(120) + "\n\n";
    var result = split(paragraph + "业".repeat(105) + "。" + "余".repeat(150));
    assertEquals(paragraph, result.getFirst().quote());
  }

  @Test
  void closingQuotesStayAttachedToSentencePunctuation() {
    String sentence = "说明".repeat(60) + "。”；";
    var result = split(sentence + "后".repeat(240));
    assertEquals(sentence, result.getFirst().quote());
  }

  @Test
  void englishSentencesSplitAtWhitespaceButNeverAtDecimalPoints() {
    String sentence = "a".repeat(110) + " 3.14 remains correct. ";
    var result = split(sentence + "b".repeat(240));
    assertEquals(sentence.stripTrailing(), result.getFirst().quote());
    assertTrue(result.getFirst().quote().contains("3.14"));
  }

  @Test
  void windowsLineEndingsKeepExactOffsets() {
    var result = split("# 第一节\r\n" + "中".repeat(110) + "\r\n\r\n## 第二节\r\n" + "文".repeat(250));
    assertTrue(result.get(1).quote().startsWith("## 第二节\r\n"));
    assertEquals(7, result.getLast().location().contentRevision());
  }

  @Test
  void fakeHeadingInsideFencedCodeDoesNotStartAnotherSection() {
    String code = "```markdown\n# 这只是代码\n一、这也只是代码\n```\n";
    var result = split("前言\n" + code + "正文");
    assertEquals(
        List.of("前言\n", code, "正文"), result.stream().map(CitationLocator.Capture::quote).toList());
  }

  @Test
  void surrogatePairsAndNoPunctuationStillObeyHardLimits() {
    var result = split("企😀业".repeat(700));
    assertTrue(result.size() > 1);
    assertEquals(
        240, result.getFirst().quote().codePointCount(0, result.getFirst().quote().length()));
  }

  @Test
  void pageAndSheetMetadataIsPreservedWithoutJoiningSources() throws Exception {
    String locations =
        mapper.writeValueAsString(
            List.of(
                java.util.Map.of("text", "# 第一页\n来源甲", "label", "第1页", "page", 1),
                java.util.Map.of("text", "来源乙", "label", "明细 A1", "sheet", "明细", "cell", "A1")));
    var document = document("来源甲\n来源乙", locations);
    var result = locator.partition(document, 513);
    assertEquals(2, result.size());
    assertEquals(1, result.get(0).location().page());
    assertEquals("明细", result.get(1).location().sheet());
    assertEquals("A1", result.get(1).location().cell());
    assertEquals(1, result.get(1).location().segmentIndex());
    for (var capture : result)
      assertTrue(locator.matches(document, capture.location(), capture.quote()));
  }

  @Test
  void manySmallSectionsStopAtTheRequestedSentinel() {
    String body = "# 节标题\n短文\n".repeat(600);
    assertEquals(513, locator.partition(document(body, "[]"), 513).size());
  }

  @Test
  void configurationIsBoundedAndPolicyDescribesTheEffectiveSize() {
    for (int invalid : new int[] {0, 63, 241, 256})
      assertThrows(IllegalArgumentException.class, () -> new CitationLocator(mapper, invalid));
    var small = new CitationLocator(mapper, 64);
    assertEquals(64, small.partitionPolicy().maxCodePoints());
    assertEquals(32, small.partitionPolicy().minimumBoundaryCodePoints());
    for (var capture : small.partition(document("企😀业".repeat(200), "[]"), 513))
      assertTrue(capture.quote().codePointCount(0, capture.quote().length()) <= 64);
    assertThrows(IllegalArgumentException.class, () -> small.partition(document("正文", "[]"), 0));
  }

  @Test
  void sourceWhitespaceIsNeverNormalizedOrReplacedWithSyntheticTitles() {
    String body = "  # 标题\r\n  原文  含空白\t\r\n## 下一节\n正文。  ";
    split(body);
  }

  @Test
  void literalHashAndNumbersInTheMiddleOfALineAreNotHeadings() {
    assertEquals(1, split("说明 # 非标题，比例1.2，金额3.14。\n继续").size());
  }

  private Document worksheet(String text) throws Exception {
    return document(
        text,
        mapper.writeValueAsString(
            List.of(
                java.util.Map.of(
                    "text",
                    text,
                    "label",
                    "销售表!A4:D4",
                    "sheet",
                    "销售表",
                    "cell",
                    "A4:D4",
                    "page",
                    2))));
  }

  @Test
  void worksheetCellsStayWholeWhenTheyFitTheChunkBudget() throws Exception {
    var locator = new CitationLocator(mapper, 100);
    String first = "A4=2026 Q1〔" + "表头".repeat(18) + "〕 | ";
    String second = "B4=12,500.50万元〔" + "收入说明".repeat(12) + "〕 | ";
    String third = "C4=12.5%〔" + "利润率说明".repeat(10) + "〕 | D4=😀";
    var source = worksheet(first + second + third);
    var parts = locator.partition(source, 20);
    assertEquals(first, parts.getFirst().quote());
    assertEquals(second, parts.get(1).quote());
    assertTrue(parts.stream().anyMatch(part -> part.quote().contains("B4=12,500.50万元")));
    assertEquals(
        source.content(),
        parts.stream()
            .map(CitationLocator.Capture::quote)
            .collect(java.util.stream.Collectors.joining()));
    for (var part : parts) {
      assertTrue(part.quote().codePointCount(0, part.quote().length()) <= 100);
      assertEquals("销售表", part.location().sheet());
      assertEquals("A4:D4", part.location().cell());
      assertEquals(2, part.location().page());
      assertTrue(locator.matches(source, part.location(), part.quote()));
    }
  }

  @Test
  void shortCellBoundaryWinsOverTheSoftMinimum() throws Exception {
    var locator = new CitationLocator(mapper, 64);
    String first = "A4=Q1 | ";
    String second = "B4=12,500.50万元〔" + "收入".repeat(20) + "〕 | ";
    var parts = locator.partition(worksheet(first + second + "C4=12.5%"), 20);
    assertEquals(first, parts.getFirst().quote());
    assertTrue(parts.get(1).quote().startsWith("B4=12,500.50万元"));
  }

  @Test
  void overlongCellFallsBackToBoundedExactUnicodeSlices() throws Exception {
    var locator = new CitationLocator(mapper, 64);
    String text = "A4=" + "企😀业".repeat(90) + " | B4=500.00元";
    var source = worksheet(text);
    var parts = locator.partition(source, 100);
    assertEquals(
        text,
        parts.stream()
            .map(CitationLocator.Capture::quote)
            .collect(java.util.stream.Collectors.joining()));
    for (var part : parts) {
      assertTrue(part.quote().codePointCount(0, part.quote().length()) <= 64);
      assertFalse(Character.isLowSurrogate(part.quote().charAt(0)));
      assertFalse(Character.isHighSurrogate(part.quote().charAt(part.quote().length() - 1)));
      assertTrue(locator.matches(source, part.location(), part.quote()));
    }
  }

  @Test
  void pipeDelimitedPlainTextDoesNotBecomeAWorksheetPolicy() {
    String text = "A4=Q1 | B4=" + "正文".repeat(70) + " | C4=500元";
    var source = document(text, "[]");
    var parts = new CitationLocator(mapper, 64).partition(source, 30);
    assertEquals(64, parts.getFirst().quote().codePointCount(0, parts.getFirst().quote().length()));
    assertNull(parts.getFirst().location().sheet());
  }

  @Test
  void multilineWorksheetCellDoesNotCreateMarkdownHeadingBoundaries() throws Exception {
    String text = "A4=备注\n# 只是单元格文字\n仍属同一个单元格 | B4=500.00元";
    var source = worksheet(text);
    var parts = locator.partition(source, 20);
    assertEquals(1, parts.size());
    assertEquals(text, parts.getFirst().quote());
    assertTrue(locator.matches(source, parts.getFirst().location(), parts.getFirst().quote()));
  }

  @Test
  void worksheetContextAddsRowKeysAndAmountsAcrossLongNotes() throws Exception {
    String row =
        "A4=2026 | B4=Q1 | C4=" + "业务备注".repeat(180) + " | D4=12,500.50万元〔上方D3=营业收入〕 | E4=12.5%";
    var source = worksheet(row);
    var parts = locator.partition(source, 512);
    var amount =
        parts.stream()
            .filter(part -> part.quote().contains("12,500.50万元"))
            .findFirst()
            .orElseThrow();
    var extra = locator.worksheetContext(source, amount, "2026 Q1 营业收入");
    assertTrue(
        extra.stream()
            .anyMatch(part -> part.quote().contains("A4=2026") && part.quote().contains("B4=Q1")));
    var keys = parts.getFirst();
    assertTrue(
        locator.worksheetContext(source, keys, "Q1 营业收入").stream()
            .anyMatch(part -> part.quote().contains("12,500.50万元")));
    assertTrue(extra.size() <= 3);
    for (var part : extra) {
      assertTrue(locator.matches(source, part.location(), part.quote()));
      assertEquals(amount.location().segmentIndex(), part.location().segmentIndex());
      assertEquals(amount.location().contentRevision(), part.location().contentRevision());
      assertTrue(part.quote().codePointCount(0, part.quote().length()) <= 240);
    }
  }

  @Test
  void rowContextNeverPullsAnotherRowOrWorksheet() throws Exception {
    String row = "A4=2026 | B4=Q1 | C4=" + "备注".repeat(200) + " | D4=500万元";
    String locations =
        mapper.writeValueAsString(
            List.of(
                java.util.Map.of("text", row, "label", "销售!A4:D4", "sheet", "销售", "cell", "A4:D4"),
                java.util.Map.of(
                    "text",
                    "OTHER_ROW_CANARY=999万元",
                    "label",
                    "销售!A5:D5",
                    "sheet",
                    "销售",
                    "cell",
                    "A5:D5"),
                java.util.Map.of(
                    "text",
                    "OTHER_SHEET_CANARY=888万元",
                    "label",
                    "内部!A4:D4",
                    "sheet",
                    "内部",
                    "cell",
                    "A4:D4")));
    var source = document(row, locations);
    var anchor = locator.indexedCapture(source, 0, 0, 20);
    var extra = locator.worksheetContext(source, anchor, "金额");
    assertFalse(extra.toString().contains("CANARY"));
    assertTrue(
        extra.stream()
            .allMatch(
                part ->
                    part.location().cell().equals("A4:D4")
                        && part.location().sheet().equals("销售")));
  }

  @Test
  void invalidStaleAndNonWorksheetAnchorsDoNotExpand() throws Exception {
    var source = worksheet("A4=2026 | B4=Q1 | C4=500万元");
    var valid = locator.partition(source, 20).getFirst();
    assertTrue(locator.worksheetContext(source, valid, "金额").isEmpty());
    assertTrue(locator.worksheetContext(source, valid, " ").isEmpty());
    assertTrue(
        locator
            .worksheetContext(
                source, new CitationLocator.Capture("changed", valid.location()), "金额")
            .isEmpty());
    var text = document("普通文档。".repeat(100), "[]");
    assertTrue(
        locator.worksheetContext(text, locator.partition(text, 20).getFirst(), "文档").isEmpty());
    assertTrue(
        locator
            .worksheetContext(
                document(source.content(), source.locationsJson()),
                new CitationLocator.Capture(
                    valid.quote(),
                    new CitationLocator.Location(
                        99,
                        "SEGMENT",
                        0,
                        valid.location().label(),
                        2,
                        "销售表",
                        "A4:D4",
                        0,
                        valid.quote().length())),
                "金额")
            .isEmpty());
  }

  @Test
  void excessiveRowPartitionCountDoesNotCreateUnboundedContext() throws Exception {
    var small = new CitationLocator(mapper, 64);
    var source = worksheet("A4=" + "企😀业".repeat(12000));
    var hit = small.indexedCapture(source, 0, 0, 30);
    assertNotNull(hit);
    assertTrue(small.matches(source, hit.location(), hit.quote()));
    assertTrue(small.worksheetContext(source, hit, "企业").isEmpty());
  }

  @Test
  void recordSelectorsFindTheRequestedRowWithoutMergingOrRewritingTheOriginalHit()
      throws Exception {
    String first = "A2=2026 | B2=Q1 | C2=" + "备注".repeat(200) + " | D2=100万元";
    String requested = "A3=2026 | B3=Q2 | C3=" + "说明".repeat(200) + " | D3=200万元";
    var source =
        document(
            first,
            mapper.writeValueAsString(
                List.of(
                    java.util.Map.of(
                        "text", first, "label", "销售!A2:D2", "sheet", "销售", "cell", "A2:D2"),
                    java.util.Map.of(
                        "text", requested, "label", "销售!A3:D3", "sheet", "销售", "cell", "A3:D3"))));
    var anchor = locator.partition(source, 50).getFirst();
    var alternatives = locator.worksheetAlternatives(source, anchor, "2026 Q2 营业收入");
    assertEquals(1, alternatives.size());
    assertEquals(alternatives, locator.worksheetAlternatives(source, anchor, "2026年第二季度营业收入"));
    assertEquals(alternatives, locator.worksheetAlternatives(source, anchor, "第二季度呢？"));
    var alternative = alternatives.getFirst();
    assertEquals("A3:D3", alternative.location().cell());
    assertTrue(locator.matches(source, alternative.location(), alternative.quote()));
    assertTrue(locator.matches(source, anchor.location(), anchor.quote()));
    assertTrue(
        locator.worksheetContext(source, alternative, "营业收入").stream()
            .anyMatch(capture -> capture.quote().contains("200万元")));
    assertTrue(locator.worksheetAlternatives(source, anchor, "2026 Q3 营业收入").isEmpty());
  }

  @Test
  void selectorComparisonIgnoresInheritedAnnotationsAndOtherSheets() throws Exception {
    String first = "A2=2026 | B2=Q1 | D2=100万元";
    var source =
        document(
            first,
            mapper.writeValueAsString(
                List.of(
                    java.util.Map.of(
                        "text", first, "label", "销售!A2:D2", "sheet", "销售", "cell", "A2:D2"),
                    java.util.Map.of(
                        "text",
                        "A3=2025 | B3=Q1〔上方B1=2026 Q2〕 | D3=300万元",
                        "label",
                        "销售!A3:D3",
                        "sheet",
                        "销售",
                        "cell",
                        "A3:D3"),
                    java.util.Map.of(
                        "text",
                        "A2=2026 | B2=Q2 | D2=400万元",
                        "label",
                        "其他!A2:D2",
                        "sheet",
                        "其他",
                        "cell",
                        "A2:D2"))));
    var anchor = locator.partition(source, 20).getFirst();
    assertTrue(locator.worksheetAlternatives(source, anchor, "2026 Q2").isEmpty());
    assertTrue(
        locator
            .worksheetAlternatives(
                source, new CitationLocator.Capture("changed", anchor.location()), "2025 Q1")
            .isEmpty());
    assertTrue(locator.worksheetAlternatives(source, anchor, "20260 Q10").isEmpty());
  }

  @Test
  void worksheetCandidateExpansionHasRowAndResultLimits() throws Exception {
    var rows = new java.util.ArrayList<java.util.Map<String, String>>();
    rows.add(java.util.Map.of("text", "A1=old", "label", "表!A1", "sheet", "表", "cell", "A1"));
    for (int number = 2; number < 515; number++)
      rows.add(
          java.util.Map.of(
              "text",
              "A" + number + "=wanted",
              "label",
              "表!A" + number,
              "sheet",
              "表",
              "cell",
              "A" + number));
    var limited = document("", mapper.writeValueAsString(rows.subList(0, 4)));
    assertEquals(
        2,
        locator
            .worksheetAlternatives(limited, locator.partition(limited, 20).getFirst(), "wanted")
            .size());
    var large = document("", mapper.writeValueAsString(rows));
    assertTrue(
        locator
            .worksheetAlternatives(large, locator.partition(large, 20).getFirst(), "wanted")
            .isEmpty());
  }
}
