package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.model.ModelUsageService;
import com.fasterxml.jackson.databind.JsonNode;
import java.security.Principal;
import java.time.Instant;
import java.util.Set;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/model-usage")
public class ModelUsageController {
  private final ModelUsageService service;

  public ModelUsageController(ModelUsageService service) {
    this.service = service;
  }

  @GetMapping("/accounts/{userId}/quota")
  public Object quota(Principal p, @PathVariable long userId) {
    return service.getQuota(p.getName(), userId);
  }

  @PutMapping("/accounts/{userId}/quota")
  public Object saveQuota(Principal p, @PathVariable long userId, @RequestBody JsonNode body) {
    if (!body.isObject()) throw new ApiException(400, "配额格式无效");
    var fields = body.fieldNames();
    while (fields.hasNext())
      if (!Set.of("version", "monthlyTokens", "maxConcurrent").contains(fields.next()))
        throw new ApiException(400, "包含不支持的配额字段");
    var version = body.path("version");
    if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 0)
      throw new ApiException(400, "配额版本无效");
    Long tokens = nullableInteger(body, "monthlyTokens");
    Long concurrent = nullableInteger(body, "maxConcurrent");
    if (concurrent != null && concurrent > 20) throw new ApiException(400, "并发上限最多20");
    return service.saveQuota(
        p.getName(),
        userId,
        version.longValue(),
        tokens,
        concurrent == null ? null : concurrent.intValue());
  }

  private Long nullableInteger(JsonNode body, String field) {
    var value = body.get(field);
    if (value == null) throw new ApiException(400, "请提供完整配额设置");
    if (value.isNull()) return null;
    if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1)
      throw new ApiException(400, "配额必须为正整数或空值");
    return value.longValue();
  }

  @GetMapping
  public Object list(
      Principal p,
      @RequestParam Instant from,
      @RequestParam Instant until,
      @RequestParam(required = false) Long userId,
      @RequestParam(required = false) Long libraryId,
      @RequestParam(required = false) String task,
      @RequestParam(required = false) String state,
      @RequestParam(required = false) String mode,
      @RequestParam(required = false) Long before,
      @RequestParam(defaultValue = "20") int size) {
    return service.list(
        p.getName(),
        new ModelUsageService.Filter(from, until, userId, libraryId, task, state, mode),
        before,
        size);
  }
}
