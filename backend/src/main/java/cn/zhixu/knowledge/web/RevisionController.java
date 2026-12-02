package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.DocumentEditLeaseService;
import cn.zhixu.knowledge.content.RevisionService;
import cn.zhixu.knowledge.content.RevisionService.RetentionItem;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.IOException;
import java.security.Principal;
import java.util.Map;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/documents/{document}/versions")
public class RevisionController {
  private final RevisionService revisions;
  private final DownloadAdmission downloads;
  private final com.fasterxml.jackson.databind.ObjectMapper mapper;

  public RevisionController(
      RevisionService revisions,
      DownloadAdmission downloads,
      com.fasterxml.jackson.databind.ObjectMapper mapper) {
    this.revisions = revisions;
    this.downloads = downloads;
    this.mapper = mapper;
  }

  public record Transition(
      @PositiveOrZero long version,
      @NotBlank String action,
      @Size(max = 500) String reason,
      @Positive Long reviewerId) {}

  public record Restore(@PositiveOrZero long currentVersion) {}

  public record Note(@PositiveOrZero long version, @NotNull @Size(max = 500) String note) {}

  public record Cleanup(
      @PositiveOrZero long documentVersion,
      @Min(1) @Max(100) int keepCount,
      @NotNull @Size(max = 100) java.util.List<@NotNull RetentionItem> candidates) {}

  @PutMapping("/{number}/note")
  public void note(
      Principal actor,
      @PathVariable long document,
      @PathVariable long number,
      @RequestHeader(value = "X-Edit-Lease", required = false) String token,
      @RequestHeader(value = "X-Edit-Fence", required = false) String fence,
      @Valid @RequestBody Note input) {
    revisions.editNote(
        actor.getName(),
        document,
        number,
        input.version(),
        input.note(),
        DocumentEditLeaseService.proof(token, fence));
  }

  @GetMapping("/retention")
  public Object retention(
      Principal actor,
      @PathVariable long document,
      @RequestParam(required = false) Integer keepCount) {
    return revisions.retention(actor.getName(), document, keepCount);
  }

  @PostMapping("/retention/cleanup")
  public void cleanup(
      Principal actor, @PathVariable long document, @Valid @RequestBody Cleanup input) {
    revisions.cleanup(
        actor.getName(), document, input.documentVersion(), input.keepCount(), input.candidates());
  }

  @GetMapping
  public Object list(Principal actor, @PathVariable long document) {
    return revisions.list(actor.getName(), document);
  }

  @GetMapping("/{number}")
  public Object preview(Principal actor, @PathVariable long document, @PathVariable long number) {
    return revisions.preview(actor.getName(), document, number);
  }

  @GetMapping("/snapshot")
  public Object snapshot(Principal actor, @PathVariable long document) {
    return revisions.snapshot(actor.getName(), document);
  }

  @GetMapping("/{number}/source")
  public Object source(
      Principal actor,
      @PathVariable long document,
      @PathVariable long number,
      jakarta.servlet.http.HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    return revisions.source(actor.getName(), document, number);
  }

  @PostMapping("/{number}/preview")
  public void sourcePreview(
      Principal actor,
      @PathVariable long document,
      @PathVariable long number,
      @RequestParam(defaultValue = "1") int page,
      jakarta.servlet.http.HttpServletResponse response)
      throws IOException {
    response.setHeader("Cache-Control", "no-store");
    downloads.download(
        actor.getName(),
        response,
        () -> {
          var preview = revisions.sourcePreview(actor.getName(), document, number, page);
          response.setContentType("application/json");
          mapper.writeValue(response.getOutputStream(), preview);
        });
  }

  @PostMapping
  public Object create(
      Principal actor,
      @PathVariable long document,
      @RequestParam long currentVersion,
      @RequestParam(defaultValue = "") String note,
      @RequestHeader(value = "X-Edit-Lease", required = false) String token,
      @RequestHeader(value = "X-Edit-Fence", required = false) String fence,
      @RequestParam MultipartFile file)
      throws IOException {
    return Map.of(
        "number",
        revisions.createFile(
            actor.getName(),
            document,
            currentVersion,
            file,
            note,
            DocumentEditLeaseService.proof(token, fence)));
  }

  @PostMapping("/{number}/transition")
  public void transition(
      Principal actor,
      @PathVariable long document,
      @PathVariable long number,
      @Valid @RequestBody Transition request) {
    revisions.transition(
        actor.getName(),
        document,
        number,
        request.version(),
        request.action(),
        request.reason(),
        request.reviewerId());
  }

  @PostMapping("/{number}/restore")
  public Object restore(
      Principal actor,
      @PathVariable long document,
      @PathVariable long number,
      @RequestHeader(value = "X-Edit-Lease", required = false) String token,
      @RequestHeader(value = "X-Edit-Fence", required = false) String fence,
      @Valid @RequestBody Restore request) {
    return Map.of(
        "number",
        revisions.restore(
            actor.getName(),
            document,
            number,
            request.currentVersion(),
            DocumentEditLeaseService.proof(token, fence)));
  }

  @PostMapping("/{number}/download")
  public void download(
      Principal actor,
      @PathVariable long document,
      @PathVariable long number,
      jakarta.servlet.http.HttpServletResponse response)
      throws IOException {
    downloads.download(
        actor.getName(),
        response,
        () ->
            revisions.download(
                actor.getName(), document, number, DownloadResponse.target(response)));
  }
}
