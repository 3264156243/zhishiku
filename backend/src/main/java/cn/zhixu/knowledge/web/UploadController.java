package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.processing.UploadService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.IOException;
import java.security.Principal;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class UploadController {
  private final UploadService uploads;

  public UploadController(UploadService uploads) {
    this.uploads = uploads;
  }

  public record Start(
      @NotBlank @Size(max = 255) String filename,
      @Positive long byteSize,
      @Pattern(regexp = "[a-f0-9]{64}") @NotNull String sha256) {}

  @GetMapping("/libraries/{library}/uploads")
  public Object list(Principal actor, @PathVariable long library) {
    return uploads.list(actor.getName(), library);
  }

  @PostMapping("/libraries/{library}/uploads")
  public Object begin(
      Principal actor, @PathVariable long library, @Valid @RequestBody Start request) {
    return uploads.begin(
        actor.getName(), library, request.filename(), request.byteSize(), request.sha256());
  }

  @GetMapping("/uploads/{id}")
  public Object status(Principal actor, @PathVariable String id) {
    return uploads.status(actor.getName(), id);
  }

  @PutMapping("/uploads/{id}/chunks/{number}")
  public void put(
      Principal actor,
      @PathVariable String id,
      @PathVariable int number,
      @RequestHeader("X-Chunk-SHA256") String sha,
      HttpServletRequest request)
      throws IOException {
    uploads.put(actor.getName(), id, number, sha, request.getInputStream());
  }

  @PostMapping("/uploads/{id}/complete")
  public Object complete(Principal actor, @PathVariable String id) throws IOException {
    return Map.of("id", uploads.complete(actor.getName(), id));
  }

  @DeleteMapping("/uploads/{id}")
  public void cancel(Principal actor, @PathVariable String id) {
    uploads.cancel(actor.getName(), id);
  }
}
