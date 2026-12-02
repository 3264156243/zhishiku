package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.identity.OffboardingService;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/users/{source}/offboarding")
public class OffboardingController {
  private final OffboardingService service;

  public OffboardingController(OffboardingService service) {
    this.service = service;
  }

  @GetMapping
  public Object snapshot(
      Principal actor,
      @PathVariable long source,
      @RequestParam(required = false) Long successorId) {
    return service.snapshot(actor.getName(), source, successorId);
  }

  @PostMapping
  public Object apply(
      Principal actor, @PathVariable long source, @RequestBody OffboardingService.Request request) {
    return service.apply(actor.getName(), source, request);
  }
}
