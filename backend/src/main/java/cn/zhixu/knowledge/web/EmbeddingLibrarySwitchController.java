package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.search.EmbeddingBatchHistory;
import cn.zhixu.knowledge.search.EmbeddingLibrarySwitch;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/embedding-index/libraries/{library}/candidate-switch")
public class EmbeddingLibrarySwitchController {
  private final EmbeddingLibrarySwitch switching;
  private final EmbeddingBatchHistory history;

  public EmbeddingLibrarySwitchController(
      EmbeddingLibrarySwitch switching, EmbeddingBatchHistory history) {
    this.switching = switching;
    this.history = history;
  }

  public record Check(@NotNull @Positive Long targetVersion) {}

  public record Apply(
      @NotNull @Positive Long targetVersion,
      @NotNull @Pattern(regexp = "[0-9a-f]{64}") String token) {}

  public record Retry(@NotNull @Pattern(regexp = "[0-9a-f]{64}") String token) {}

  @GetMapping("/batches")
  public EmbeddingBatchHistory.Page batches(
      Principal actor,
      @PathVariable long library,
      @RequestParam(required = false) @Positive Long before) {
    return history.list(actor.getName(), library, before);
  }

  @PostMapping("/batches/{id}/retry")
  @ResponseStatus(org.springframework.http.HttpStatus.ACCEPTED)
  public EmbeddingBatchHistory.Retried retry(
      Principal actor,
      @PathVariable long library,
      @PathVariable @Positive long id,
      @Valid @RequestBody Retry input) {
    return history.retry(actor.getName(), library, id, input.token());
  }

  @PostMapping("/build-preview")
  public EmbeddingLibrarySwitch.BuildPreview buildPreview(
      Principal actor, @PathVariable long library, @Valid @RequestBody Check input) {
    return switching.buildPreview(actor.getName(), library, input.targetVersion());
  }

  @PostMapping("/build")
  @ResponseStatus(org.springframework.http.HttpStatus.ACCEPTED)
  public EmbeddingLibrarySwitch.BuildResult build(
      Principal actor, @PathVariable long library, @Valid @RequestBody Apply input) {
    return switching.submitBuild(actor.getName(), library, input.targetVersion(), input.token());
  }

  @PostMapping("/preview")
  public EmbeddingLibrarySwitch.Preview preview(
      Principal actor, @PathVariable long library, @Valid @RequestBody Check input) {
    return switching.preview(actor.getName(), library, input.targetVersion());
  }

  @PostMapping("/apply")
  public EmbeddingLibrarySwitch.Result apply(
      Principal actor, @PathVariable long library, @Valid @RequestBody Apply input) {
    return switching.apply(actor.getName(), library, input.targetVersion(), input.token());
  }
}
