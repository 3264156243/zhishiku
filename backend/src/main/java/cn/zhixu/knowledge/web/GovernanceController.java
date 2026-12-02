package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.GovernanceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class GovernanceController {
  public record Settings(
      @NotBlank @Size(max = 200) String name,
      @NotNull @Size(max = 1000) String description,
      @Min(1) @Max(10995116277760L) long quotaBytes,
      @PositiveOrZero Integer documentLimit,
      @PositiveOrZero long version) {}

  public record Lifecycle(@NotBlank String action, @PositiveOrZero long version) {}

  public record Version(@PositiveOrZero long version) {}

  public record Owner(@Positive long userId, @PositiveOrZero long version) {}

  public record Access(
      @NotNull Boolean restricted,
      @NotNull @Size(max = 200) List<@Positive Long> userIds,
      @PositiveOrZero long version) {}

  private final GovernanceService governance;
  private final DownloadAdmission downloads;
  private final ObjectMapper mapper;

  public GovernanceController(
      GovernanceService governance, DownloadAdmission downloads, ObjectMapper mapper) {
    this.governance = governance;
    this.downloads = downloads;
    this.mapper = mapper;
  }

  @PutMapping("/libraries/{id}/settings")
  public void settings(
      Principal principal, @PathVariable long id, @Valid @RequestBody Settings input) {
    governance.settings(
        principal.getName(),
        id,
        input.name(),
        input.description(),
        input.quotaBytes(),
        input.documentLimit(),
        input.version());
  }

  @GetMapping("/libraries/{id}/capacity")
  public ContentRepository.Capacity capacity(Principal principal, @PathVariable long id) {
    return governance.capacity(principal.getName(), id);
  }

  @PostMapping("/libraries/{id}/lifecycle")
  public void lifecycle(
      Principal principal, @PathVariable long id, @Valid @RequestBody Lifecycle input) {
    governance.lifecycle(principal.getName(), id, input.action(), input.version());
  }

  @GetMapping("/libraries/recycle-bin")
  public Object recycledLibraries(Principal principal) {
    return org.springframework.http.ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(governance.recycledLibraries(principal.getName()));
  }

  @PostMapping("/libraries/{id}/owner")
  public void owner(Principal principal, @PathVariable long id, @Valid @RequestBody Owner input) {
    governance.transferOwner(principal.getName(), id, input.userId(), input.version());
  }

  @GetMapping("/libraries/{id}/recycle-bin")
  public Object recycledDocuments(Principal principal, @PathVariable long id) {
    return governance.recycledDocuments(principal.getName(), id);
  }

  @GetMapping("/documents/{id}/access")
  public Object access(Principal principal, @PathVariable long id) {
    return governance.access(principal.getName(), id);
  }

  @PutMapping("/documents/{id}/access")
  public void access(Principal principal, @PathVariable long id, @Valid @RequestBody Access input) {
    governance.access(
        principal.getName(), id, input.restricted(), input.userIds(), input.version());
  }

  @DeleteMapping("/documents/{id}")
  public void delete(Principal principal, @PathVariable long id, @RequestParam long version) {
    governance.deleteDocument(principal.getName(), id, version);
  }

  @PostMapping("/documents/{id}/restore")
  public void restore(
      Principal principal, @PathVariable long id, @Valid @RequestBody Version input) {
    governance.restoreDocument(principal.getName(), id, input.version());
  }

  @PostMapping("/documents/{id}/download")
  public void download(
      Principal principal, @PathVariable long id, jakarta.servlet.http.HttpServletResponse response)
      throws java.io.IOException {
    downloads.download(
        principal.getName(),
        response,
        () -> governance.download(principal.getName(), id, DownloadResponse.target(response)));
  }

  @PostMapping("/documents/{id}/preview")
  public void preview(
      Principal principal,
      @PathVariable long id,
      @RequestParam long revision,
      @RequestParam(defaultValue = "1") int page,
      jakarta.servlet.http.HttpServletResponse response)
      throws java.io.IOException {
    response.setHeader("Cache-Control", "no-store");
    downloads.download(
        principal.getName(),
        response,
        () -> {
          var preview = governance.preview(principal.getName(), id, revision, page);
          response.setContentType("application/json");
          mapper.writeValue(response.getOutputStream(), preview);
        });
  }
}
