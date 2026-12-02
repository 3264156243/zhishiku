package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.notes.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class NoteOrganizationController {
  private final NoteOrganizationService groups;
  private final NoteOriginService origins;
  private final NoteService notes;
  private final ConversationNoteService conversion;

  public NoteOrganizationController(
      NoteOrganizationService groups,
      NoteOriginService origins,
      NoteService notes,
      ConversationNoteService conversion) {
    this.groups = groups;
    this.origins = origins;
    this.notes = notes;
    this.conversion = conversion;
  }

  public record Create(@NotBlank String kind, @NotBlank @Size(max = 120) String name) {}

  public record Rename(@PositiveOrZero long version, @NotBlank @Size(max = 120) String name) {}

  public record Assign(
      @PositiveOrZero long version,
      @Positive Long folderId,
      @NotNull @Size(max = 10) List<@Positive Long> tagIds) {}

  public record Save(@PositiveOrZero long version) {}

  @GetMapping("/note-groups")
  public Object groups(Principal p) {
    return groups.groups(p.getName());
  }

  @PostMapping("/note-groups")
  public Object create(Principal p, @Valid @RequestBody Create r) {
    return groups.create(p.getName(), r.kind(), r.name());
  }

  @PutMapping("/note-groups/{id}")
  public Object rename(Principal p, @PathVariable long id, @Valid @RequestBody Rename r) {
    return groups.rename(p.getName(), id, r.version(), r.name());
  }

  @DeleteMapping("/note-groups/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(Principal p, @PathVariable long id, @RequestParam long version) {
    groups.delete(p.getName(), id, version);
  }

  @GetMapping("/notes/{id}")
  public Object note(Principal p, @PathVariable long id) {
    return notes.get(p.getName(), id);
  }

  @DeleteMapping("/notes/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteNote(Principal p, @PathVariable long id, @RequestParam long version) {
    groups.deleteNote(p.getName(), id, version);
  }

  @GetMapping("/notes/{id}/organization")
  public Object organization(Principal p, @PathVariable long id) {
    return groups.get(p.getName(), id);
  }

  @PutMapping("/notes/{id}/organization")
  public Object assign(Principal p, @PathVariable long id, @Valid @RequestBody Assign r) {
    return groups.assign(p.getName(), id, r.version(), r.folderId(), r.tagIds());
  }

  @GetMapping("/notes/{id}/origin")
  public Object origin(Principal p, @PathVariable long id) {
    return origins.detail(p.getName(), id);
  }

  @PostMapping("/conversations/{id}/turns/{turn}/note")
  public Object convert(
      Principal p, @PathVariable long id, @PathVariable long turn, @Valid @RequestBody Save r) {
    return conversion.save(p.getName(), id, turn, r.version());
  }
}
