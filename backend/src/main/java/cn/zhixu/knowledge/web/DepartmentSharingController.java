package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.DepartmentSharingService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/libraries/{library}/department-shares")
public class DepartmentSharingController {
  public record Save(
      @Positive long departmentId,
      @NotBlank String role,
      boolean canDownload,
      Boolean includeDescendants,
      @PositiveOrZero long version) {}

  private final DepartmentSharingService shares;

  public DepartmentSharingController(DepartmentSharingService shares) {
    this.shares = shares;
  }

  @GetMapping
  public Object directory(Principal actor, @PathVariable long library) {
    return shares.directory(actor.getName(), library);
  }

  @GetMapping("/candidates")
  public Object candidates(
      Principal actor, @PathVariable long library, @RequestParam(defaultValue = "") String q) {
    return shares.candidates(actor.getName(), library, q);
  }

  @PutMapping
  public void save(Principal actor, @PathVariable long library, @Valid @RequestBody Save request) {
    shares.save(
        actor.getName(),
        library,
        request.departmentId(),
        request.role(),
        request.canDownload(),
        request.includeDescendants(),
        request.version());
  }

  @DeleteMapping("/{department}")
  public void revoke(
      Principal actor,
      @PathVariable long library,
      @PathVariable long department,
      @RequestParam long version) {
    shares.revoke(actor.getName(), library, department, version);
  }
}
