package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.integration.ApiCredentialService;
import com.fasterxml.jackson.databind.JsonNode;
import java.security.Principal;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/api-credentials")
public class ApiCredentialController {
  private final ApiCredentialService service;

  public ApiCredentialController(ApiCredentialService service) {
    this.service = service;
  }

  @GetMapping
  public Object list(Principal p) {
    return service.list(p.getName());
  }

  @PostMapping
  public Object create(Principal p, @RequestBody JsonNode body) {
    fields(body, Set.of("name", "scopes", "libraryIds", "expiresAt"));
    return service.create(p.getName(), settings(body));
  }

  @PostMapping("/{id}/rotate")
  public Object rotate(Principal p, @PathVariable String id, @RequestBody JsonNode body) {
    fields(body, Set.of("name", "scopes", "libraryIds", "expiresAt", "version"));
    return service.rotate(p.getName(), id, version(body), settings(body));
  }

  @PostMapping("/{id}/revoke")
  public void revoke(Principal p, @PathVariable String id, @RequestBody JsonNode body) {
    fields(body, Set.of("version"));
    service.revoke(p.getName(), id, version(body));
  }

  private void fields(JsonNode body, Set<String> supported) {
    if (!body.isObject() || body.size() != supported.size())
      throw new ApiException(400, "请提供完整凭据字段");
    var names = body.fieldNames();
    while (names.hasNext())
      if (!supported.contains(names.next())) throw new ApiException(400, "包含不支持的凭据字段");
  }

  private long version(JsonNode body) {
    var value = body.path("version");
    if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0)
      throw new ApiException(400, "凭据版本无效");
    return value.longValue();
  }

  private ApiCredentialService.Settings settings(JsonNode body) {
    if (!body.path("name").isTextual()
        || !body.path("expiresAt").isTextual()
        || !body.path("scopes").isArray()
        || body.path("scopes").size() > ApiCredentialService.SCOPES.size()
        || !body.path("libraryIds").isArray()
        || body.path("libraryIds").size() > 20) throw new ApiException(400, "凭据字段格式无效");
    Set<String> scopes = new HashSet<>();
    Set<Long> libraries = new HashSet<>();
    for (var node : body.path("scopes"))
      if (!node.isTextual() || !scopes.add(node.textValue()))
        throw new ApiException(400, "作用域格式无效或重复");
    for (var node : body.path("libraryIds"))
      if (!node.isIntegralNumber() || !node.canConvertToLong() || !libraries.add(node.longValue()))
        throw new ApiException(400, "知识库标识格式无效或重复");
    Instant expiry;
    try {
      expiry = Instant.parse(body.path("expiresAt").textValue());
    } catch (java.time.format.DateTimeParseException e) {
      throw new ApiException(400, "到期时间需为包含时区的ISO时间");
    }
    return new ApiCredentialService.Settings(
        body.path("name").textValue(), scopes, libraries, expiry);
  }
}
