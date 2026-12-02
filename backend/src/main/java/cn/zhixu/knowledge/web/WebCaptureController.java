package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.processing.WebCaptureService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.security.Principal;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/libraries/{library}/web-captures")
public class WebCaptureController {
  public record Request(@NotBlank @Size(max = 512) String url, @Size(max = 36) String requestId) {}

  private final WebCaptureService captures;

  public WebCaptureController(WebCaptureService captures) {
    this.captures = captures;
  }

  @GetMapping("/capability")
  public ResponseEntity<WebCaptureService.Capability> capability(
      Principal actor, @PathVariable long library) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(captures.capability(actor.getName(), library));
  }

  @PostMapping
  public WebCaptureService.Result capture(
      Principal actor, @PathVariable long library, @Valid @RequestBody Request request) {
    return captures.capture(actor.getName(), library, request.url(), request.requestId());
  }
}
