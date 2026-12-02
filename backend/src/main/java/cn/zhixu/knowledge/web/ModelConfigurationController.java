package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.model.ModelConfigurationService;
import com.fasterxml.jackson.databind.JsonNode;
import java.security.Principal;
import java.util.Set;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/model-configuration")
public class ModelConfigurationController {
  private final ModelConfigurationService service;

  public ModelConfigurationController(ModelConfigurationService service) {
    this.service = service;
  }

  private long integer(JsonNode input, String field) {
    var value = input.path(field);
    if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0)
      throw new ApiException(400, "请提供有效的非负整数");
    return value.longValue();
  }

  private void fields(JsonNode input, Set<String> allowed) {
    if (!input.isObject()) throw new ApiException(400, "配置格式无效");
    input
        .fieldNames()
        .forEachRemaining(
            name -> {
              if (!allowed.contains(name)) throw new ApiException(400, "包含当前不支持的配置项");
            });
  }

  @GetMapping
  public Object get(Principal p) {
    return service.get(p.getName());
  }

  @GetMapping("/capabilities")
  public Object capabilities(Principal p) {
    return service.capabilities(p.getName());
  }

  @GetMapping("/revisions")
  public Object history(
      Principal p,
      @RequestParam(required = false) Long before,
      @RequestParam(defaultValue = "10") int size) {
    return service.history(p.getName(), before, size);
  }

  @GetMapping("/revisions/{revision}")
  public Object revision(Principal p, @PathVariable long revision) {
    return service.getRevision(p.getName(), revision);
  }

  @PutMapping
  public Object save(Principal p, @RequestBody JsonNode body) {
    fields(body, Set.of("version", "parameters", "changeNote"));
    var params = body.path("parameters");
    fields(params, Set.of("topK", "searchMode", "temperature", "contextBudget"));
    long top = integer(params, "topK"), budget = integer(params, "contextBudget");
    if (top > 50
        || budget > 64000
        || !params.path("searchMode").isTextual()
        || !params.path("temperature").isNumber()
        || !body.path("changeNote").isTextual()) throw new ApiException(400, "配置字段类型或范围无效");
    return service.save(
        p.getName(),
        new ModelConfigurationService.Draft(
            integer(body, "version"),
            new ModelConfigurationService.Parameters(
                (int) top,
                params.get("searchMode").asText(),
                params.get("temperature").decimalValue(),
                (int) budget),
            body.get("changeNote").asText()));
  }

  @PostMapping("/publish")
  public Object publish(Principal p, @RequestBody JsonNode body) {
    fields(body, Set.of("version"));
    return service.publish(p.getName(), integer(body, "version"));
  }

  @PostMapping("/activate")
  public Object activate(Principal p, @RequestBody JsonNode body) {
    fields(body, Set.of("version", "revision"));
    long revision = integer(body, "revision");
    if (revision == 0) throw new ApiException(400, "修订号需大于0");
    return service.activate(p.getName(), integer(body, "version"), revision);
  }
}
