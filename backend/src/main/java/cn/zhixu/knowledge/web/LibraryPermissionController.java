package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.LibraryPermissionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class LibraryPermissionController {
  private final LibraryPermissionService service;

  public LibraryPermissionController(LibraryPermissionService service) {
    this.service = service;
  }

  public record Member(
      @Positive long userId, @NotNull @Size(min = 1, max = 6) List<@NotNull String> permissions) {}

  public record Mode(@NotBlank String mode, @PositiveOrZero long version) {}

  public record Visibility(
      @NotBlank @Size(max = 32) String visibility, @NotNull @PositiveOrZero Long version) {}

  @GetMapping("/library-permissions")
  public Object dictionary() {
    return service.dictionary();
  }

  @GetMapping("/libraries/manageable")
  public Object manageable(Principal p) {
    return service.manageable(p.getName());
  }

  @PutMapping("/libraries/{id}/member-permissions")
  public void member(Principal p, @PathVariable long id, @Valid @RequestBody Member r) {
    service.member(p.getName(), id, r.userId(), r.permissions());
  }

  @PutMapping("/libraries/{id}/publish-mode")
  public void mode(Principal p, @PathVariable long id, @Valid @RequestBody Mode r) {
    service.mode(p.getName(), id, r.mode(), r.version());
  }

  @PutMapping("/libraries/{id}/enterprise-visibility")
  public void visibility(
      Principal p,
      @SessionAttribute("accountVersion") long sessionVersion,
      @PathVariable long id,
      @Valid @RequestBody Visibility request) {
    service.enterpriseVisibility(p.getName(), sessionVersion, id, request.visibility(), request.version());
  }
}
