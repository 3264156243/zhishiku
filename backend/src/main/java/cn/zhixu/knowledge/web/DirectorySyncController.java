package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.organization.DirectorySyncService;
import java.security.Principal;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/directory-sync")
public class DirectorySyncController {
  private final DirectorySyncService service;

  public DirectorySyncController(DirectorySyncService service) {
    this.service = service;
  }

  @GetMapping
  public DirectorySyncService.Overview overview(Principal actor) {
    return service.overview(actor.getName());
  }

  @PostMapping
  public DirectorySyncService.Run start(
      Principal actor, @RequestBody DirectorySyncService.Start input) {
    return service.start(actor.getName(), input);
  }

  @PostMapping("/{id}/pages")
  public DirectorySyncService.Run stage(
      Principal actor, @PathVariable UUID id, @RequestBody DirectorySyncService.Page page) {
    return service.stage(actor.getName(), id, page);
  }

  @PostMapping("/{id}/commit")
  public DirectorySyncService.Run commit(Principal actor, @PathVariable UUID id) {
    return service.commit(actor.getName(), id);
  }

  @PostMapping("/{id}/incomplete")
  public DirectorySyncService.Run incomplete(Principal actor, @PathVariable UUID id) {
    return service.incomplete(actor.getName(), id);
  }
}
