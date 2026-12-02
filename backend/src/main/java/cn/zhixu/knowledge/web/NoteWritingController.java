package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.notes.NoteWritingReferences;
import cn.zhixu.knowledge.notes.NoteWritingSelection;
import cn.zhixu.knowledge.notes.NoteWritingSelection.Operation;
import cn.zhixu.knowledge.notes.NoteWritingService;
import com.fasterxml.jackson.databind.JsonNode;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/notes/{id}/writing")
public class NoteWritingController {
  private static final Set<String> FIELDS =
      Set.of("version", "startUtf16", "endUtf16", "operation", "targetLanguage");
  private static final Set<String> GENERATION_FIELDS =
      Set.of(
          "version",
          "startUtf16",
          "endUtf16",
          "operation",
          "targetLanguage",
          "requestId",
          "references");

  private record Range(long version, int start, int end, Operation operation, String language) {}

  private final NoteWritingSelection selection;
  private final NoteWritingService writing;

  public NoteWritingController(NoteWritingSelection selection, NoteWritingService writing) {
    this.selection = selection;
    this.writing = writing;
  }

  @GetMapping("/availability")
  public ResponseEntity<NoteWritingService.Availability> availability(
      Principal actor, @PathVariable long id) {
    return privateResponse(writing.availability(actor.getName(), id));
  }

  @GetMapping("/references")
  public ResponseEntity<NoteWritingReferences.Preview> references(
      Principal actor,
      @PathVariable long id,
      @RequestParam long documentId,
      @RequestParam long version) {
    return privateResponse(
        writing.reference(
            actor.getName(), id, new NoteWritingReferences.Request(documentId, version)));
  }

  @PostMapping("/preflight")
  public ResponseEntity<NoteWritingSelection.Validated> preflight(
      Principal actor, @PathVariable long id, @RequestBody JsonNode request) {
    var range = readRange(request, FIELDS);
    return privateResponse(
        selection.validate(
            actor.getName(),
            id,
            range.version(),
            range.start(),
            range.end(),
            range.operation(),
            range.language()));
  }

  @PostMapping("/generate")
  public ResponseEntity<NoteWritingService.Suggestion> generate(
      Principal actor, @PathVariable long id, @RequestBody JsonNode request) {
    var range = readRange(request, GENERATION_FIELDS);
    UUID key = uuid(request, "requestId");
    var references = readReferences(request);
    return privateResponse(
        writing.generate(
            actor.getName(),
            id,
            range.version(),
            range.start(),
            range.end(),
            range.operation(),
            range.language(),
            key,
            references));
  }

  private static List<NoteWritingReferences.Request> readReferences(JsonNode request) {
    var node = request.path("references");
    if (node.isMissingNode()) return List.of();
    if (!node.isArray() || node.size() > NoteWritingReferences.MAX_REFERENCES)
      throw new ApiException(400, "最多提供三份参考资料的编号和版本");
    var result = new ArrayList<NoteWritingReferences.Request>();
    for (var entry : node) {
      if (!entry.isObject() || entry.size() != 2) throw new ApiException(400, "参考资料只接受编号和版本");
      result.add(
          new NoteWritingReferences.Request(
              number(entry, "documentId", Long.MAX_VALUE),
              number(entry, "version", Long.MAX_VALUE)));
    }
    return List.copyOf(result);
  }

  @PostMapping("/apply")
  public ResponseEntity<NoteWritingService.Application> apply(
      Principal actor, @PathVariable long id, @RequestBody JsonNode request) {
    if (!request.isObject() || request.size() != 1) throw new ApiException(400, "请提供唯一的写作建议标识");
    return privateResponse(writing.apply(actor.getName(), id, uuid(request, "candidateId")));
  }

  private static <T> ResponseEntity<T> privateResponse(T result) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
  }

  private static Range readRange(JsonNode request, Set<String> allowedFields) {
    if (!request.isObject()) throw invalid();
    var fields = request.fieldNames();
    while (fields.hasNext()) {
      if (!allowedFields.contains(fields.next())) throw invalid();
    }
    long version = number(request, "version", Long.MAX_VALUE);
    int start = (int) number(request, "startUtf16", Integer.MAX_VALUE);
    int end = (int) number(request, "endUtf16", Integer.MAX_VALUE);
    var operationNode = request.path("operation");
    if (!operationNode.isTextual()) throw invalid();
    Operation operation;
    try {
      operation = Operation.valueOf(operationNode.textValue());
    } catch (IllegalArgumentException unknownOperation) {
      throw invalid();
    }
    var target = request.path("targetLanguage");
    if (!target.isMissingNode() && !target.isTextual()) throw invalid();

    return new Range(version, start, end, operation, target.textValue());
  }

  private static UUID uuid(JsonNode body, String field) {
    var value = body.path(field);
    if (!value.isTextual()
        || !value
            .textValue()
            .matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
      throw new ApiException(400, "请提供格式正确的写作请求或建议标识");
    return UUID.fromString(value.textValue());
  }

  private static long number(JsonNode body, String field, long limit) {
    var value = body.path(field);
    if (!value.isIntegralNumber()
        || !value.canConvertToLong()
        || value.longValue() < 0
        || value.longValue() > limit) throw invalid();
    return value.longValue();
  }

  private static ApiException invalid() {
    return new ApiException(400, "请提供笔记版本、整数选区和受支持的写作操作");
  }
}
