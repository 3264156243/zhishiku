package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.notes.NoteAttachmentService;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.io.IOException;
import java.security.Principal;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/notes/{id}/attachments")
public class NoteAttachmentController {
  public record Add(
      @NotNull @PositiveOrZero Long version, @Positive long documentId, @Positive long revision) {}

  private final NoteAttachmentService attachments;
  private final DownloadAdmission downloads;

  public NoteAttachmentController(NoteAttachmentService attachments, DownloadAdmission downloads) {
    this.attachments = attachments;
    this.downloads = downloads;
  }

  @GetMapping
  public NoteAttachmentService.Snapshot list(
      Principal principal, @PathVariable long id, HttpServletResponse response) {
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    return attachments.forExport(principal.getName(), id, null);
  }

  @PostMapping
  public NoteAttachmentService.Snapshot add(
      Principal principal,
      @PathVariable long id,
      @Valid @RequestBody Add request,
      HttpServletResponse response) {
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    return attachments.add(
        principal.getName(), id, request.version(), request.documentId(), request.revision());
  }

  @DeleteMapping("/{attachmentId}")
  public NoteAttachmentService.Snapshot remove(
      Principal principal,
      @PathVariable long id,
      @PathVariable long attachmentId,
      @RequestParam @PositiveOrZero long version,
      HttpServletResponse response) {
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    return attachments.remove(principal.getName(), id, attachmentId, version);
  }

  @GetMapping("/{attachmentId}/file")
  public void download(
      Principal principal,
      @PathVariable long id,
      @PathVariable long attachmentId,
      HttpServletResponse response)
      throws IOException {
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    downloads.download(
        principal.getName(),
        response,
        () ->
            attachments.download(
                principal.getName(), id, attachmentId, DownloadResponse.target(response)));
  }
}
