package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.DocumentShareService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.security.Principal;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class DocumentShareController {
  private final DocumentShareService shares;

  public DocumentShareController(DocumentShareService shares) {
    this.shares = shares;
  }

  public record Create(
      @NotBlank @Pattern(regexp = "[A-Za-z0-9_.-]{3,64}") String recipient,
      @Min(1) @Max(10080) int minutes) {}

  public record Resolve(String token) {}

  @GetMapping("/documents/{document}/shares")
  public List<DocumentShareService.Share> list(Principal actor, @PathVariable long document) {
    return shares.list(actor.getName(), document);
  }

  @PostMapping("/documents/{document}/shares")
  public ResponseEntity<DocumentShareService.Created> create(
      Principal actor, @PathVariable long document, @Valid @RequestBody Create request) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(shares.create(actor.getName(), document, request.recipient(), request.minutes()));
  }

  @DeleteMapping("/documents/{document}/shares/{id:[a-f0-9]{32}}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void revoke(Principal actor, @PathVariable long document, @PathVariable String id) {
    shares.revoke(actor.getName(), document, id);
  }

  @PostMapping("/document-shares/status")
  public ResponseEntity<DocumentShareService.Status> status(
      Principal actor, @RequestBody Resolve request) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(shares.status(actor.getName(), request.token()));
  }

  @PostMapping("/document-shares/resolve")
  public ResponseEntity<DocumentShareService.Preview> resolve(
      Principal actor, @RequestBody Resolve request) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(shares.resolve(actor.getName(), request.token()));
  }
}
