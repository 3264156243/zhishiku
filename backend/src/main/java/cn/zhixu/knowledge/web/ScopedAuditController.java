package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.audit.ScopedAuditService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class ScopedAuditController {
  private final ScopedAuditService service;

  public ScopedAuditController(ScopedAuditService service) {
    this.service = service;
  }

  public record Change(
      @NotNull @PositiveOrZero Long version,
      @NotNull @Size(max = 200) List<@NotNull @Positive Long> libraryIds) {}

  @GetMapping("/audit/libraries")
  public Object libraries(Principal p) {
    return service.libraries(p.getName());
  }

  @GetMapping("/audit/libraries/{id}/events")
  public Object events(
      Principal p,
      @PathVariable long id,
      @RequestParam(defaultValue = "operations") String kind,
      @RequestParam(defaultValue = "9223372036854775807") long before) {
    return service.events(p.getName(), id, kind, before);
  }

  @GetMapping("/admin/users/{id}/audit-access")
  public Object policy(Principal p, @PathVariable long id) {
    return service.policy(p.getName(), id);
  }

  @PutMapping("/admin/users/{id}/audit-access")
  public void set(Principal p, @PathVariable long id, @Valid @RequestBody Change request) {
    service.set(p.getName(), id, request.version(), request.libraryIds());
  }
}
