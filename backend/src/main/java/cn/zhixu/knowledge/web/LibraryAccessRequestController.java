package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.LibraryAccessRequestService;
import com.fasterxml.jackson.databind.JsonNode;
import java.security.Principal;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class LibraryAccessRequestController {
  private final LibraryAccessRequestService service;

  public LibraryAccessRequestController(LibraryAccessRequestService service) {
    this.service = service;
  }

  private static void fields(JsonNode body, Set<String> required, Set<String> optional) {
    if (!body.isObject()) throw new ApiException(400, "请求字段无效");
    var names = new HashSet<String>();
    body.fieldNames().forEachRemaining(names::add);
    if (!names.containsAll(required)
        || names.stream().anyMatch(n -> !required.contains(n) && !optional.contains(n)))
      throw new ApiException(400, "请求字段无效");
  }

  private static String text(JsonNode body, String field) {
    if (!body.path(field).isTextual()) throw new ApiException(400, "请求字段类型无效");
    return body.path(field).textValue();
  }

  private static long integer(JsonNode body, String field) {
    var value = body.path(field);
    if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0)
      throw new ApiException(400, "版本或期限需为有效整数");
    return value.longValue();
  }

  private static int days(JsonNode body) {
    long value = integer(body, "durationDays");
    if (value < 1 || value > 30) throw new ApiException(400, "期限需为1至30天");
    return (int) value;
  }

  private static List<String> permissions(JsonNode body) {
    var values = body.path("permissions");
    if (!values.isArray() || values.isEmpty() || values.size() > 3)
      throw new ApiException(400, "申请权限无效");
    var result = new ArrayList<String>();
    for (var value : values) {
      if (!value.isTextual()) throw new ApiException(400, "申请权限无效");
      result.add(value.textValue());
    }
    return result;
  }

  @GetMapping("/libraries/{library}/access-entry")
  public Object entry(Principal p, @PathVariable long library) {
    return service.entry(p.getName(), library);
  }

  @PostMapping("/libraries/{library}/access-entry")
  public Object rotate(Principal p, @PathVariable long library, @RequestBody JsonNode body) {
    fields(body, Set.of("version"), Set.of());
    return service.rotate(p.getName(), library, integer(body, "version"));
  }

  @PostMapping("/libraries/{library}/access-entry/disable")
  public Object disable(Principal p, @PathVariable long library, @RequestBody JsonNode body) {
    fields(body, Set.of("version"), Set.of());
    return service.disable(p.getName(), library, integer(body, "version"));
  }

  @PostMapping("/access-requests/resolve")
  public Object resolve(Principal p, @RequestBody JsonNode body) {
    fields(body, Set.of("code"), Set.of());
    return service.resolve(p.getName(), text(body, "code"));
  }

  @PostMapping("/access-requests")
  public Object submit(Principal p, @RequestBody JsonNode body) {
    fields(body, Set.of("code", "permissions", "reason"), Set.of("durationDays"));
    return service.submit(
        p.getName(),
        text(body, "code"),
        permissions(body),
        body.has("durationDays") ? days(body) : 1,
        text(body, "reason"));
  }

  @GetMapping("/access-requests/mine")
  public Object mine(Principal p, @RequestParam(defaultValue = "9223372036854775807") long before) {
    return service.mine(p.getName(), before);
  }

  @GetMapping("/access-requests/incoming")
  public Object incoming(
      Principal p, @RequestParam(defaultValue = "9223372036854775807") long before) {
    return service.incoming(p.getName(), before);
  }

  @GetMapping("/libraries/{library}/access-requests")
  public Object list(
      Principal p,
      @PathVariable long library,
      @RequestParam(defaultValue = "PENDING") String state,
      @RequestParam(defaultValue = "9223372036854775807") long before) {
    return service.list(p.getName(), library, state, before);
  }

  @PostMapping("/access-requests/{id}/approve")
  public Object approve(Principal p, @PathVariable long id, @RequestBody JsonNode body) {
    fields(body, Set.of("version", "permissions", "durationDays", "comment"), Set.of());
    return service.approve(
        p.getName(),
        id,
        integer(body, "version"),
        permissions(body),
        days(body),
        text(body, "comment"));
  }

  @PostMapping("/access-requests/{id}/reject")
  public Object reject(Principal p, @PathVariable long id, @RequestBody JsonNode body) {
    fields(body, Set.of("version", "comment"), Set.of());
    return service.reject(p.getName(), id, integer(body, "version"), text(body, "comment"));
  }

  @PostMapping("/access-requests/{id}/withdraw")
  public Object withdraw(Principal p, @PathVariable long id, @RequestBody JsonNode body) {
    fields(body, Set.of("version"), Set.of());
    return service.withdraw(p.getName(), id, integer(body, "version"));
  }

  @PostMapping("/access-requests/{id}/revoke")
  public Object revoke(Principal p, @PathVariable long id, @RequestBody JsonNode body) {
    fields(body, Set.of("version", "comment"), Set.of());
    return service.revoke(p.getName(), id, integer(body, "version"), text(body, "comment"));
  }
}
