package cn.zhixu.knowledge.conversation;

import cn.zhixu.knowledge.content.ContentRepository.Document;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class CitationLocator {
  public record Location(
      long contentRevision,
      String kind,
      Integer segmentIndex,
      String label,
      Integer page,
      String sheet,
      String cell,
      int start,
      int end) {}

  public record Capture(String quote, Location location) {}

  public record PartitionPolicy(
      String algorithm, int maxCodePoints, int minimumBoundaryCodePoints) {}

  private static final Pattern TERMS = Pattern.compile("[\\p{L}\\p{N}]+");
  private static final Pattern CELL_BOUNDARY =
      Pattern.compile(" \\| (?=[A-Z]{1,3}[1-9][0-9]*(?::[A-Z]{1,3}[1-9][0-9]*)?=)");
  private static final Pattern NUMERIC_CELL =
      Pattern.compile(
          "(?:^|\\|\\s*)[A-Z]{1,3}[1-9][0-9]*(?::[A-Z]{1,3}[1-9][0-9]*)?=\\s*[-+¥￥$€(]?[0-9]");
  private static final Pattern HEADING =
      Pattern.compile(
          "(?:#{1,6}[\\t ]+\\S.*|第[一二三四五六七八九十百千万零〇0-9]+[章节篇卷部].*|"
              + "[一二三四五六七八九十百]+[、．][\\t ]*\\S.*|[0-9]+(?:\\.[0-9]+){1,5}[\\t ]+\\S.*)");
  private static final Pattern SETEXT = Pattern.compile("(?:={3,}|-{3,})");
  private final ObjectMapper mapper;
  private final PartitionPolicy partitionPolicy;

  public CitationLocator(ObjectMapper mapper) {
    this(mapper, 240);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public CitationLocator(
      ObjectMapper mapper,
      @org.springframework.beans.factory.annotation.Value(
              "${knowledge.embedding.chunk-max-code-points:240}")
          int maxCodePoints) {
    if (maxCodePoints < 64 || maxCodePoints > 240)
      throw new IllegalArgumentException(
          "Embedding chunk size must be between 64 and 240 code points");
    this.mapper = mapper;
    this.partitionPolicy =
        new PartitionPolicy(
            "headings-paragraphs-cells-v3", maxCodePoints, Math.min(100, maxCodePoints / 2));
  }

  public PartitionPolicy partitionPolicy() {
    return partitionPolicy;
  }

  public Capture capture(Document document, String question) {
    var terms = TERMS.matcher(question).results().map(match -> match.group()).distinct().toList();
    if (terms.isEmpty()) terms = List.of(question);
    var expression =
        Pattern.compile(
            terms.stream().map(Pattern::quote).collect(java.util.stream.Collectors.joining("|")),
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    JsonNode segments = segments(document);
    Capture selected = null;
    int bestScore = -1;
    for (int index = 0; index < segments.size(); index++) {
      var segment = segments.get(index);
      String text = segment.path("text").asText();
      var captured = excerpt(document, expression, text, index, segment);
      if (captured == null
          && segment.path("sheet").isTextual()
          && segment.path("cell").isTextual()
          && expression.matcher(segment.path("sheet").asText()).find()
          && !text.isBlank()) {
        int end = text.offsetByCodePoints(0, Math.min(240, text.codePointCount(0, text.length())));
        captured = captureAt(document, text, index, segment, 0, end);
      }
      if (captured == null) continue;
      if (!segment.path("sheet").isTextual() || !segment.path("cell").isTextual()) return captured;
      // A worksheet header may match the question but contain no answer. Prefer a
      // matching data row with its explicit cell values and source header context.
      long matchedTerms =
          expression
              .matcher(text)
              .results()
              .map(match -> match.group().toLowerCase(java.util.Locale.ROOT))
              .distinct()
              .count();
      int values = (int) Math.min(20, NUMERIC_CELL.matcher(text).results().count());
      int score = (int) matchedTerms * 100 + values;
      if (score > bestScore) {
        selected = captured;
        bestScore = score;
      }
    }
    if (selected != null) return selected;
    if (!segments.isEmpty()) return null;
    return excerpt(document, expression, document.content(), null, null);
  }

  private Capture excerpt(
      Document document, Pattern expression, String text, Integer index, JsonNode segment) {
    var match = expression.matcher(text);
    if (!match.find()) return null;
    int preceding = text.codePointCount(0, match.start());
    int start = text.offsetByCodePoints(match.start(), -Math.min(60, preceding));
    int length = Math.min(240, text.codePointCount(start, text.length()));
    int end = text.offsetByCodePoints(start, length);
    return captureAt(document, text, index, segment, start, end);
  }

  public List<Capture> partition(Document document, int maximum) {
    if (maximum < 1) throw new IllegalArgumentException("Partition limit must be positive");
    var segments = segments(document);
    var result = new java.util.ArrayList<Capture>();
    if (segments.isEmpty()) {
      partitionText(document, document.content(), null, null, maximum, result);
    } else {
      for (int i = 0; i < segments.size() && result.size() < maximum; i++) {
        var metadata = segments.get(i);
        partitionText(document, metadata.path("text").asText(), i, metadata, maximum, result);
      }
    }
    return result;
  }

  /** OCR can split a field label and its value into separate source lines. */
  public Capture followingOcrValue(Document document, Capture anchor) {
    var position = anchor.location();
    if (position.segmentIndex() == null || !anchor.quote().stripTrailing().matches("(?s).*[:：]$"))
      return null;
    var segments = segments(document);
    var row = segments.path(position.segmentIndex());
    var next = segments.path(position.segmentIndex() + 1);
    if (!row.path("confidence").isNumber()
        || !next.path("confidence").isNumber()
        || !row.path("page").equals(next.path("page"))) return null;
    String value = next.path("text").asText().strip();
    if (value.isEmpty()
        || value.indexOf('：') >= 0
        || value.indexOf(':') >= 0
        || value.codePointCount(0, value.length()) > 240) return null;
    String text = next.path("text").asText();
    return captureAt(document, text, position.segmentIndex() + 1, next, 0, text.length());
  }

  /** At most two better lexical record candidates within the already authorized worksheet. */
  public List<Capture> worksheetAlternatives(Document document, Capture anchor, String query) {
    if (anchor == null
        || anchor.location() == null
        || query == null
        || query.isBlank()
        || !matches(document, anchor.location(), anchor.quote())
        || anchor.location().sheet() == null
        || anchor.location().cell() == null) return List.of();
    var rows = segments(document);
    if (rows.size() > 512) return List.of();
    // Match record selectors against actual cell values, excluding inherited header annotations.
    var words =
        Pattern.compile("[A-Za-z]+[0-9]+|[0-9]+(?:\\.[0-9]+)?|[\\p{IsHan}]{2,}|[A-Za-z]{2,}")
            .matcher(normalizePeriods(query))
            .results()
            .map(m -> m.group().toLowerCase(java.util.Locale.ROOT))
            .distinct()
            .toList();
    if (words.isEmpty()) return List.of();
    java.util.function.ToIntFunction<String> score =
        text -> {
          String values =
              normalizePeriods(text.replaceAll("〔[^〕]*〕", "")).toLowerCase(java.util.Locale.ROOT);
          return (int)
              words.stream()
                  .filter(
                      word ->
                          Pattern.compile(
                                  "(?<![A-Za-z0-9])" + Pattern.quote(word) + "(?![A-Za-z0-9])")
                              .matcher(values)
                              .find())
                  .count();
        };
    int original =
        score.applyAsInt(rows.get(anchor.location().segmentIndex()).path("text").asText());
    var ranked = new java.util.ArrayList<Capture>();
    for (int index = 0; index < rows.size(); index++) {
      var row = rows.get(index);
      if (index == anchor.location().segmentIndex()
          || !anchor.location().sheet().equals(row.path("sheet").asText())
          || !row.path("cell").isTextual()) continue;
      String text = row.path("text").asText();
      if (score.applyAsInt(text) <= original) continue;
      int end =
          text.offsetByCodePoints(
              0, Math.min(partitionPolicy.maxCodePoints(), text.codePointCount(0, text.length())));
      if (end > 0) ranked.add(captureAt(document, text, index, row, 0, end));
    }
    return ranked.stream()
        .sorted(
            java.util.Comparator.<Capture>comparingInt(
                    capture ->
                        score.applyAsInt(
                            rows.get(capture.location().segmentIndex()).path("text").asText()))
                .reversed())
        .limit(2)
        .toList();
  }

  private String normalizePeriods(String text) {
    // Canonicalize a standard record selector, without interpreting intent or generating answers.
    var matcher = Pattern.compile("第?([一二三四1-4])季度").matcher(text);
    var result = new StringBuilder();
    while (matcher.find()) {
      int quarter = "一二三四".indexOf(matcher.group(1));
      String value = quarter < 0 ? matcher.group(1) : Integer.toString(quarter + 1);
      matcher.appendReplacement(result, " Q" + value + " ");
    }
    matcher.appendTail(result);
    return result.toString();
  }

  /** Independent source excerpts from the same worksheet row; the original hit stays unchanged. */
  public List<Capture> worksheetContext(Document document, Capture anchor, String query) {
    if (anchor == null
        || anchor.location() == null
        || query == null
        || query.isBlank()
        || !matches(document, anchor.location(), anchor.quote())) return List.of();
    var position = anchor.location();
    if (position.segmentIndex() == null || position.sheet() == null || position.cell() == null)
      return List.of();
    var segment = segments(document).get(position.segmentIndex());
    var candidates = new java.util.ArrayList<Capture>();
    partitionText(
        document, segment.path("text").asText(), position.segmentIndex(), segment, 513, candidates);
    if (candidates.size() > 512) return List.of();
    var terms = TERMS.matcher(query).results().map(match -> match.group()).distinct().toList();
    if (terms.isEmpty()) terms = List.of(query);
    var expression =
        Pattern.compile(
            terms.stream().map(Pattern::quote).collect(java.util.stream.Collectors.joining("|")),
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    java.util.function.Predicate<Capture> alreadyCovered =
        capture ->
            capture.location().start() >= position.start()
                && capture.location().end() <= position.end();
    var result = new java.util.ArrayList<Capture>();
    // Preserve early identifying fields even when the retrieved value is near the row's end.
    if (!candidates.isEmpty() && !alreadyCovered.test(candidates.getFirst()))
      result.add(candidates.getFirst());
    java.util.function.ToIntFunction<Capture> score =
        capture -> {
          int matches =
              (int)
                  expression
                      .matcher(capture.quote())
                      .results()
                      .map(match -> match.group().toLowerCase(java.util.Locale.ROOT))
                      .distinct()
                      .count();
          int numeric = (int) Math.min(20, NUMERIC_CELL.matcher(capture.quote()).results().count());
          return matches * 100 + numeric;
        };
    candidates.stream()
        .filter(capture -> !alreadyCovered.test(capture) && score.applyAsInt(capture) > 0)
        .sorted(
            java.util.Comparator.comparingInt(score)
                .reversed()
                .thenComparingInt(
                    capture -> Math.abs(capture.location().start() - position.start()))
                .thenComparingInt(capture -> capture.location().start()))
        .forEach(
            capture -> {
              if (result.size() < 3 && !result.contains(capture)) result.add(capture);
            });
    return List.copyOf(result);
  }

  private void partitionText(
      Document document,
      String text,
      Integer index,
      JsonNode segment,
      int maximum,
      List<Capture> result) {
    var boundaries = structure(text);
    var cells = new java.util.TreeSet<Integer>();
    boolean worksheet =
        segment != null && segment.path("sheet").isTextual() && segment.path("cell").isTextual();
    if (worksheet) CELL_BOUNDARY.matcher(text).results().forEach(match -> cells.add(match.end()));
    for (int start = 0; start < text.length() && result.size() < maximum; ) {
      int hardEnd = start;
      for (int count = 0;
          count < partitionPolicy.maxCodePoints() && hardEnd < text.length();
          count++) hardEnd += Character.charCount(text.codePointAt(hardEnd));
      Integer heading = worksheet ? null : boundaries.headings().higher(start);
      int end = heading != null && heading <= hardEnd ? heading : hardEnd;
      Integer cell = cells.floor(hardEnd);
      if (end == hardEnd && hardEnd < text.length() && cell != null && cell > start) {
        end = cell;
      } else if (end == hardEnd
          && (heading == null || heading > hardEnd)
          && hardEnd < text.length()) {
        int minimum =
            text.offsetByCodePoints(
                start,
                Math.min(
                    partitionPolicy.minimumBoundaryCodePoints(),
                    text.codePointCount(start, hardEnd)));
        Integer paragraph = boundaries.paragraphs().floor(hardEnd);
        if (paragraph != null && paragraph >= minimum && paragraph > start) end = paragraph;
        else {
          int sentence = -1, line = -1;
          for (int cursor = start; cursor < hardEnd; ) {
            int code = text.codePointAt(cursor);
            cursor += Character.charCount(code);
            if (cursor < minimum) continue;
            if (code == '\n') line = cursor;
            boolean stop =
                "。！？；!?;".indexOf(code) >= 0
                    || (code == '.'
                        && (cursor == text.length()
                            || Character.isWhitespace(text.codePointAt(cursor))));
            if (stop) {
              int closed = cursor;
              while (closed < hardEnd && "\"'”’」』）》）)]".indexOf(text.codePointAt(closed)) >= 0)
                closed += Character.charCount(text.codePointAt(closed));
              sentence = closed;
            }
          }
          if (sentence > start) end = sentence;
          else if (line > start) end = line;
        }
      }
      if (!text.substring(start, end).isBlank()) {
        result.add(captureAt(document, text, index, segment, start, end));
      }
      start = end;
    }
  }

  private record Structure(
      java.util.NavigableSet<Integer> headings, java.util.NavigableSet<Integer> paragraphs) {}

  /** Only use source boundaries; never prepend a title or normalize the indexed text. */
  private Structure structure(String text) {
    var headings = new java.util.TreeSet<Integer>();
    var paragraphs = new java.util.TreeSet<Integer>();
    char fence = 0;
    int fenceLength = 0, previousStart = -1;
    String previous = "";
    for (int start = 0; start < text.length(); ) {
      int newline = text.indexOf('\n', start);
      int end = newline < 0 ? text.length() : newline + 1;
      String value = text.substring(start, end).strip();
      int markers = 0;
      if (!value.isEmpty() && (value.charAt(0) == '`' || value.charAt(0) == '~'))
        while (markers < value.length() && value.charAt(markers) == value.charAt(0)) markers++;
      if (fence != 0) {
        if (markers >= fenceLength
            && value.charAt(0) == fence
            && value.substring(markers).isBlank()) {
          fence = 0;
          headings.add(end);
        }
      } else if (markers >= 3) {
        headings.add(start);
        fence = value.charAt(0);
        fenceLength = markers;
      } else if (HEADING.matcher(value).matches()) {
        headings.add(start);
      } else if (SETEXT.matcher(value).matches() && previousStart >= 0 && !previous.isBlank()) {
        headings.add(previousStart);
      } else if (value.isBlank()) {
        paragraphs.add(end);
      }
      previousStart = start;
      previous = value;
      start = end;
    }
    return new Structure(headings, paragraphs);
  }

  public Capture indexedCapture(Document document, int segmentIndex, int start, int end) {
    var segments = segments(document);
    if (segmentIndex == -1 && segments.isEmpty()) {
      return captureAt(document, document.content(), null, null, start, end);
    }
    if (segmentIndex < 0 || segmentIndex >= segments.size()) return null;
    var segment = segments.get(segmentIndex);
    return captureAt(document, segment.path("text").asText(), segmentIndex, segment, start, end);
  }

  private Capture captureAt(
      Document document, String text, Integer index, JsonNode segment, int start, int end) {
    if (start < 0 || end <= start || end > text.length()) return null;
    String label =
        index == null
            ? "正文第"
                + (text.substring(0, start).chars().filter(ch -> ch == '\n').count() + 1)
                + "行附近"
            : segment.path("label").asText();
    return new Capture(
        text.substring(start, end),
        new Location(
            document.contentRevision(),
            index == null ? "BODY" : "SEGMENT",
            index,
            label,
            index == null || !segment.path("page").isIntegralNumber()
                ? null
                : segment.get("page").intValue(),
            index == null ? null : nullableText(segment, "sheet"),
            index == null ? null : nullableText(segment, "cell"),
            start,
            end));
  }

  private String nullableText(JsonNode node, String field) {
    return node.path(field).isTextual() ? node.get(field).asText() : null;
  }

  private JsonNode segments(Document document) {
    try {
      var value =
          mapper.readTree(document.locationsJson() == null ? "[]" : document.locationsJson());
      if (value == null || !value.isArray())
        throw new IllegalStateException("Invalid source locations");
      return value;
    } catch (java.io.IOException failure) {
      throw new IllegalStateException("Invalid source locations", failure);
    }
  }

  public boolean matches(Document document, Location location, String quote) {
    if (location.contentRevision() != document.contentRevision()) return false;
    JsonNode segments = segments(document);
    String text;
    if ("SEGMENT".equals(location.kind())) {
      if (location.segmentIndex() == null
          || location.segmentIndex() < 0
          || location.segmentIndex() >= segments.size()) return false;
      var segment = segments.get(location.segmentIndex());
      if (!java.util.Objects.equals(location.label(), segment.path("label").asText())
          || !java.util.Objects.equals(location.sheet(), nullableText(segment, "sheet"))
          || !java.util.Objects.equals(location.cell(), nullableText(segment, "cell")))
        return false;
      Integer page =
          segment.path("page").isIntegralNumber() ? segment.get("page").intValue() : null;
      if (!java.util.Objects.equals(location.page(), page)) return false;
      text = segment.path("text").asText();
    } else if ("BODY".equals(location.kind())
        && location.segmentIndex() == null
        && segments.isEmpty()) {
      text = document.content();
    } else return false;
    return location.start() >= 0
        && location.end() > location.start()
        && location.end() <= text.length()
        && text.substring(location.start(), location.end()).equals(quote);
  }
}
