package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.notes.NoteService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.IOException;
import java.security.Principal;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api")
public class ContentController {
  private final ContentService content;
  private final NoteService notes;
  private final cn.zhixu.knowledge.processing.DocumentImportService imports;

  public ContentController(
      ContentService c,
      NoteService n,
      cn.zhixu.knowledge.processing.DocumentImportService imports) {
    content = c;
    notes = n;
    this.imports = imports;
  }

  public record CreateLibrary(
      @NotBlank @Size(max = 200) String name,
      @NotNull @Size(max = 1000) String description,
      @Size(max = 16) String libraryType,
      @Positive Long departmentId,
      @Size(max = 32) String visibility) {}

  public record Member(@Positive long userId, @NotBlank String role, Boolean canDownload) {}

  public record Transition(
      @PositiveOrZero long version,
      @NotBlank String action,
      @Size(max = 500) String reason,
      @Positive Long reviewerId) {}

  public record Note(
      @NotBlank @Size(max = 200) String title,
      @NotNull @Size(max = NoteService.MAX_CONTENT_LENGTH) String content,
      @PositiveOrZero long version) {}

  public record NoteRestore(
      @PositiveOrZero long currentVersion, @PositiveOrZero long targetVersion) {}

  @GetMapping("/libraries")
  public Object libraries(Principal p) {
    return content.libraries(p.getName());
  }

  @GetMapping("/libraries/creation-options")
  public Object creationOptions(Principal p) {
    return content.libraryCreationOptions(p.getName());
  }

  @PostMapping("/libraries")
  public Object create(Principal p, @Valid @RequestBody CreateLibrary r) {
    return Map.of(
        "id",
        content.createLibrary(
            p.getName(),
            r.name(),
            r.description(),
            r.libraryType(),
            r.departmentId(),
            r.visibility()));
  }

  @GetMapping("/libraries/{id}/members")
  public Object members(Principal p, @PathVariable long id) {
    return content.members(p.getName(), id);
  }

  @GetMapping("/libraries/{id}/member-candidates")
  public Object candidates(
      Principal p, @PathVariable long id, @RequestParam(defaultValue = "") String q) {
    return content.candidates(p.getName(), id, q);
  }

  @PutMapping("/libraries/{id}/members")
  public void member(Principal p, @PathVariable long id, @Valid @RequestBody Member r) {
    content.member(p.getName(), id, r.userId(), r.role(), r.canDownload());
  }

  @DeleteMapping("/libraries/{id}/members/{user}")
  public void revoke(Principal p, @PathVariable long id, @PathVariable long user) {
    content.revoke(p.getName(), id, user);
  }

  @GetMapping("/libraries/{id}/documents")
  public Object documents(
      Principal p,
      @PathVariable long id,
      @RequestParam(required = false) Long folder,
      @RequestParam(required = false) Long tag) {
    return content.documents(p.getName(), id, folder, tag);
  }

  @PostMapping("/libraries/{id}/documents")
  public Object upload(Principal p, @PathVariable long id, @RequestParam MultipartFile file)
      throws IOException {
    String name = file.getOriginalFilename();
    String lower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
    long document =
        lower.endsWith(".txt") || lower.endsWith(".md")
            ? content.upload(p.getName(), id, name, file.getBytes())
            : imports.submit(p.getName(), id, file);
    return Map.of("id", document);
  }

  @GetMapping("/documents/{id}")
  public Object read(Principal p, @PathVariable long id) {
    return content.read(p.getName(), id);
  }

  @PostMapping("/documents/{id}/transition")
  public void transition(Principal p, @PathVariable long id, @Valid @RequestBody Transition r) {
    content.transition(p.getName(), id, r.version(), r.action(), r.reason(), r.reviewerId());
  }

  @GetMapping("/search")
  public Object search(Principal p, @RequestParam(defaultValue = "") String q) {
    return content.search(p.getName(), q);
  }

  @GetMapping("/notes")
  public Object notes(Principal p) {
    return notes.list(p.getName());
  }

  @PostMapping("/notes")
  public Object createNote(Principal p, @Valid @RequestBody Note r) {
    return Map.of("id", notes.create(p.getName(), r.title(), r.content()));
  }

  @PutMapping("/notes/{id}")
  public Object updateNote(Principal p, @PathVariable long id, @Valid @RequestBody Note r) {
    return notes.update(p.getName(), id, r.title(), r.content(), r.version());
  }

  @GetMapping("/notes/{id}/history")
  public Object noteHistory(Principal p, @PathVariable long id) {
    return notes.history(p.getName(), id);
  }

  @GetMapping("/notes/{id}/history/{version}")
  public Object noteRevision(Principal p, @PathVariable long id, @PathVariable long version) {
    return notes.revision(p.getName(), id, version);
  }

  @PostMapping("/notes/{id}/restore")
  public Object restoreNote(
      Principal p,
      @PathVariable long id,
      @Valid @RequestBody NoteRestore r,
      HttpServletRequest request) {
    var keys = Collections.list(request.getHeaders("Idempotency-Key"));
    UUID key = null;
    if (!keys.isEmpty()) {
      if (keys.size() != 1
          || !keys.getFirst()
              .matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
        throw new ApiException(400, "请提供唯一且格式正确的恢复请求标识");
      key = UUID.fromString(keys.getFirst());
    }
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(notes.restore(p.getName(), id, r.currentVersion(), r.targetVersion(), key));
  }
}
