package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.RetentionHoldService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/documents/{document}/retention-hold")
public class RetentionHoldController {
  private final RetentionHoldService service;

  public RetentionHoldController(RetentionHoldService service) {
    this.service = service;
  }

  public record Change(
      @NotNull @PositiveOrZero Long version,
      @NotNull Boolean active,
      @NotBlank @Size(max = 1000) String reason) {}

  @GetMapping
  public Object get(Principal actor, @PathVariable long document) {
    return service.get(actor.getName(), document);
  }

  @PostMapping
  public Object change(
      Principal actor, @PathVariable long document, @Valid @RequestBody Change request) {
    return service.set(
        actor.getName(), document, request.version(), request.active(), request.reason());
  }

  @GetMapping("/history")
  public Object history(
      Principal actor,
      @PathVariable long document,
      @RequestParam(defaultValue = "9223372036854775807") long before) {
    return service.history(actor.getName(), document, before);
  }
}
