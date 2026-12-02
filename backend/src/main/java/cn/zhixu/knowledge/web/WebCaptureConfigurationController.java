package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.processing.WebCaptureConfigurationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/web-capture-configuration")
public class WebCaptureConfigurationController {
  public record Settings(
      @NotNull Boolean enabled,
      @NotNull @Size(max = 50) List<@NotBlank @Size(max = 253) String> allowedHosts,
      @PositiveOrZero long version) {}

  private final WebCaptureConfigurationService configuration;

  public WebCaptureConfigurationController(WebCaptureConfigurationService configuration) {
    this.configuration = configuration;
  }

  @GetMapping
  public ResponseEntity<WebCaptureConfigurationService.Configuration> read(Principal actor) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(configuration.read(actor.getName()));
  }

  @PutMapping
  public WebCaptureConfigurationService.Configuration save(
      Principal actor, @Valid @RequestBody Settings request) {
    return configuration.save(
        actor.getName(), request.enabled(), request.allowedHosts(), request.version());
  }
}
