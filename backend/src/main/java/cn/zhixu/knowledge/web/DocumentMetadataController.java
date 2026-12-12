package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.DocumentEditLeaseService;
import cn.zhixu.knowledge.content.DocumentMetadataService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.security.Principal;
import java.time.Instant;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/documents/{id}")
public class DocumentMetadataController {
  private final DocumentMetadataService service;

  public DocumentMetadataController(DocumentMetadataService service) {
    this.service = service;
  }

  public record Metadata(
      String title, String source, String attribution, @PositiveOrZero long version) {}

  public record ClassifiedMetadata(
      String title,
      String source,
      String attribution,
      @NotNull @PositiveOrZero Long version,
      String securityLevel) {}

  public record Validity(
      Instant effectiveFrom,
      Instant expiresAt,
      @Positive Long replacementDocumentId,
      @PositiveOrZero long version) {}

  @GetMapping("/metadata")
  public Object read(Principal actor, @PathVariable long id) {
    return service.read(actor.getName(), id);
  }

  @PutMapping("/metadata")
  public void metadata(
      Principal actor,
      @PathVariable long id,
      @RequestHeader(value = "X-Edit-Lease", required = false) String token,
      @RequestHeader(value = "X-Edit-Fence", required = false) String fence,
      @Valid @RequestBody Metadata request) {
    service.saveMetadata(
        actor.getName(),
        id,
        request.title(),
        request.source(),
        request.attribution(),
        request.version(),
        DocumentEditLeaseService.proof(token, fence));
  }

  @PutMapping("/validity")
  public void validity(
      Principal actor, @PathVariable long id, @Valid @RequestBody Validity request) {
    service.saveValidity(
        actor.getName(),
        id,
        request.effectiveFrom(),
        request.expiresAt(),
        request.replacementDocumentId(),
        request.version());
  }

  @PutMapping("/metadata/v2")
  public void classifiedMetadata(
      Principal actor,
      @PathVariable long id,
      @RequestHeader(value = "X-Edit-Lease", required = false) String token,
      @RequestHeader(value = "X-Edit-Fence", required = false) String fence,
      @Valid @RequestBody ClassifiedMetadata request) {
    service.saveMetadataV2(
        actor.getName(),
        id,
        request.title(),
        request.source(),
        request.attribution(),
        request.version(),
        request.securityLevel(),
        DocumentEditLeaseService.proof(token, fence));
  }
}
