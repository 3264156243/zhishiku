package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.ClassificationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class ClassificationController {
  private final ClassificationService service;

  public ClassificationController(ClassificationService service) {
    this.service = service;
  }

  public record Folder(
      @NotBlank @Size(max = 100) String name,
      @Positive Long parentId,
      @PositiveOrZero long version) {}

  public record Tag(@NotBlank @Size(max = 50) String name, @PositiveOrZero long version) {}

  public record Organization(
      @Positive Long folderId,
      @NotNull @Size(max = 20) List<@Positive Long> tagIds,
      @PositiveOrZero long version) {}

  @GetMapping("/libraries/{library}/folders")
  public Object folders(Principal actor, @PathVariable long library) {
    return service.folders(actor.getName(), library);
  }

  @PostMapping("/libraries/{library}/folders")
  public Object createFolder(
      Principal actor, @PathVariable long library, @Valid @RequestBody Folder request) {
    return Map.of(
        "id",
        service.folder(actor.getName(), library, null, request.name(), request.parentId(), 0));
  }

  @PutMapping("/libraries/{library}/folders/{id}")
  public void updateFolder(
      Principal actor,
      @PathVariable long library,
      @PathVariable long id,
      @Valid @RequestBody Folder request) {
    service.folder(
        actor.getName(), library, id, request.name(), request.parentId(), request.version());
  }

  @DeleteMapping("/libraries/{library}/folders/{id}")
  public void deleteFolder(
      Principal actor,
      @PathVariable long library,
      @PathVariable long id,
      @RequestParam long version) {
    service.deleteFolder(actor.getName(), library, id, version);
  }

  @GetMapping("/libraries/{library}/tags")
  public Object tags(Principal actor, @PathVariable long library) {
    return service.tags(actor.getName(), library);
  }

  @PostMapping("/libraries/{library}/tags")
  public Object createTag(
      Principal actor, @PathVariable long library, @Valid @RequestBody Tag request) {
    return Map.of("id", service.tag(actor.getName(), library, null, request.name(), 0));
  }

  @PutMapping("/libraries/{library}/tags/{id}")
  public void updateTag(
      Principal actor,
      @PathVariable long library,
      @PathVariable long id,
      @Valid @RequestBody Tag request) {
    service.tag(actor.getName(), library, id, request.name(), request.version());
  }

  @DeleteMapping("/libraries/{library}/tags/{id}")
  public void deleteTag(
      Principal actor,
      @PathVariable long library,
      @PathVariable long id,
      @RequestParam long version) {
    service.deleteTag(actor.getName(), library, id, version);
  }

  @GetMapping("/documents/{id}/organization")
  public Object organization(Principal actor, @PathVariable long id) {
    return service.organization(actor.getName(), id);
  }

  @PutMapping("/documents/{id}/organization")
  public void organize(
      Principal actor, @PathVariable long id, @Valid @RequestBody Organization request) {
    service.organize(actor.getName(), id, request.folderId(), request.tagIds(), request.version());
  }
}
