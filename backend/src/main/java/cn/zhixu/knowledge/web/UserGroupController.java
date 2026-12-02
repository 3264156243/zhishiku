package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.UserGroupService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class UserGroupController {
  private final UserGroupService groups;

  public UserGroupController(UserGroupService groups) {
    this.groups = groups;
  }

  public record Update(
      @NotNull @PositiveOrZero Long version,
      @NotBlank @Size(max = 100) String name,
      @NotNull String type,
      @NotNull String operator,
      @NotNull Boolean enabled,
      @NotNull @Size(max = 500) List<Long> memberIds,
      @NotNull @Size(max = 20) List<Long> departmentIds,
      @NotNull @Size(max = 100) List<Long> accountIds) {
    UserGroupService.Spec spec() {
      return new UserGroupService.Spec(
          name, type, operator, enabled, memberIds, departmentIds, accountIds);
    }
  }

  public record Save(
      @Positive long groupId,
      @NotNull @Size(min = 1, max = 3) List<@NotNull String> permissions,
      @NotNull @PositiveOrZero Long version) {}

  @GetMapping("/admin/user-groups")
  public Object list(
      Principal actor,
      @RequestParam(defaultValue = "") String q,
      @RequestParam(required = false) Long before) {
    return groups.list(actor.getName(), q, before == null ? Long.MAX_VALUE : before);
  }

  @GetMapping("/admin/user-groups/{id}")
  public Object read(Principal actor, @PathVariable long id) {
    return groups.read(actor.getName(), id);
  }

  @PostMapping("/admin/user-groups")
  @ResponseStatus(HttpStatus.CREATED)
  public Object create(Principal actor, @RequestBody UserGroupService.Spec request) {
    return groups.create(actor.getName(), request);
  }

  @PutMapping("/admin/user-groups/{id}")
  public Object update(Principal actor, @PathVariable long id, @Valid @RequestBody Update request) {
    return groups.update(actor.getName(), id, request.version(), request.spec());
  }

  @PostMapping("/admin/user-groups/preview")
  public Object preview(
      Principal actor,
      @RequestBody UserGroupService.Spec request,
      @RequestParam(defaultValue = "0") long after) {
    return groups.preview(actor.getName(), request, after);
  }

  @GetMapping("/admin/user-groups/user-candidates")
  public Object users(
      Principal actor,
      @RequestParam(defaultValue = "") String q,
      @RequestParam(required = false) Long before) {
    return groups.candidates(actor.getName(), q, before == null ? Long.MAX_VALUE : before);
  }

  @GetMapping("/admin/user-groups/department-candidates")
  public Object departments(Principal actor, @RequestParam(defaultValue = "") String q) {
    return groups.departments(actor.getName(), q);
  }

  @GetMapping("/libraries/{library}/group-grants")
  public Object grants(Principal actor, @PathVariable long library) {
    return groups.grants(actor.getName(), library);
  }

  @GetMapping("/libraries/{library}/group-grants/candidates")
  public Object candidates(
      Principal actor,
      @PathVariable long library,
      @RequestParam(defaultValue = "") String q,
      @RequestParam(required = false) Long before) {
    return groups.grantCandidates(
        actor.getName(), library, q, before == null ? Long.MAX_VALUE : before);
  }

  @PutMapping("/libraries/{library}/group-grants")
  public void save(Principal actor, @PathVariable long library, @Valid @RequestBody Save request) {
    groups.saveGrant(
        actor.getName(), library, request.groupId(), request.permissions(), request.version());
  }

  @DeleteMapping("/libraries/{library}/group-grants/{group}")
  public void revoke(
      Principal actor,
      @PathVariable long library,
      @PathVariable long group,
      @RequestParam long version) {
    groups.revokeGrant(actor.getName(), library, group, version);
  }
}
