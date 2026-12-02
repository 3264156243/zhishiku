package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.notes.NoteWritingSelection;
import cn.zhixu.knowledge.notes.NoteWritingSelection.Operation;
import com.fasterxml.jackson.databind.JsonNode;
import java.security.Principal;
import java.util.Set;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/notes/{id}/writing")
public class NoteWritingController {
  private static final Set<String> FIELDS =
      Set.of("version", "startUtf16", "endUtf16", "operation", "targetLanguage");
  private final NoteWritingSelection selection;

  public NoteWritingController(NoteWritingSelection selection) {
    this.selection = selection;
  }

  @PostMapping("/preflight")
  public ResponseEntity<NoteWritingSelection.Validated> preflight(
      Principal actor, @PathVariable long id, @RequestBody JsonNode request) {
    if (!request.isObject()) throw invalid();
    var fields = request.fieldNames();
    while (fields.hasNext()) {
      if (!FIELDS.contains(fields.next())) throw invalid();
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

    var result =
        selection.validate(actor.getName(), id, version, start, end, operation, target.textValue());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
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
