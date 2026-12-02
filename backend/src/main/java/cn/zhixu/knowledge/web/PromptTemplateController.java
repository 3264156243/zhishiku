package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.model.PromptTemplateService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/prompt-templates/{key}")
public class PromptTemplateController {
  public record Version(@PositiveOrZero long version) {
    @com.fasterxml.jackson.annotation.JsonCreator(
        mode = com.fasterxml.jackson.annotation.JsonCreator.Mode.DELEGATING)
    public static Version parse(com.fasterxml.jackson.databind.JsonNode input) {
      return new Version(integer(input, "version"));
    }
  }

  public record Activate(@PositiveOrZero long version, @Positive long revision) {
    @com.fasterxml.jackson.annotation.JsonCreator(
        mode = com.fasterxml.jackson.annotation.JsonCreator.Mode.DELEGATING)
    public static Activate parse(com.fasterxml.jackson.databind.JsonNode input) {
      return new Activate(integer(input, "version"), integer(input, "revision"));
    }
  }

  private static long integer(com.fasterxml.jackson.databind.JsonNode input, String field) {
    if (input == null
        || !input.isObject()
        || !input.path(field).isIntegralNumber()
        || !input.path(field).canConvertToLong()
        || input.get(field).longValue() < 0)
      throw new cn.zhixu.knowledge.common.ApiException(400, "请提供非负整数版本号");
    return input.get(field).longValue();
  }

  private final PromptTemplateService service;

  public PromptTemplateController(PromptTemplateService service) {
    this.service = service;
  }

  @GetMapping
  public Object get(Principal principal, @PathVariable String key) {
    return service.get(principal.getName(), key);
  }

  @PutMapping
  public Object save(
      Principal principal,
      @PathVariable String key,
      @RequestBody com.fasterxml.jackson.databind.JsonNode input) {
    if (!input.path("systemPrompt").isTextual()
        || !input.path("businessPrompt").isTextual()
        || !input.path("changeNote").isTextual())
      throw new cn.zhixu.knowledge.common.ApiException(400, "提示词与版本说明需使用文字");
    return service.save(
        principal.getName(),
        key,
        new PromptTemplateService.Draft(
            integer(input, "version"),
            input.get("systemPrompt").asText(),
            input.get("businessPrompt").asText(),
            input.get("changeNote").asText()));
  }

  @PostMapping("/publish")
  public Object publish(
      Principal principal, @PathVariable String key, @Valid @RequestBody Version input) {
    return service.publish(principal.getName(), key, input.version());
  }

  @PostMapping("/activate")
  public Object activate(
      Principal principal, @PathVariable String key, @Valid @RequestBody Activate input) {
    return service.activate(principal.getName(), key, input.version(), input.revision());
  }

  @GetMapping("/revisions")
  public Object history(
      Principal principal,
      @PathVariable String key,
      @RequestParam(required = false) Long before,
      @RequestParam(defaultValue = "10") int size) {
    return service.history(principal.getName(), key, before, size);
  }

  @GetMapping("/revisions/{revision}")
  public Object revision(
      Principal principal, @PathVariable String key, @PathVariable long revision) {
    return service.getRevision(principal.getName(), key, revision);
  }
}
