package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.EvaluationRunService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/libraries/{library}/evaluation-sets/{set}/runs")
public class EvaluationRunController {
  public record Create(
      @NotNull @Positive Long snapshot, @NotBlank @Size(max = 36) String requestId) {}

  public record Next(
      @NotNull @Positive Long snapshot, @NotNull @Min(1) @Max(100) Integer position) {}

  public record Cancel(@NotNull @Positive Long snapshot) {}

  private final EvaluationRunService runs;

  public EvaluationRunController(EvaluationRunService runs) {
    this.runs = runs;
  }

  @GetMapping
  public EvaluationRunService.Page list(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @RequestParam long snapshot,
      @RequestParam(defaultValue = "9223372036854775807") long before) {
    return runs.list(actor.getName(), library, set, snapshot, before);
  }

  @PostMapping
  public EvaluationRunService.Run create(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @Valid @RequestBody Create body) {
    return runs.create(actor.getName(), library, set, body.snapshot(), body.requestId());
  }

  @GetMapping("/{run}")
  public EvaluationRunService.Detail detail(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @PathVariable long run,
      @RequestParam long snapshot) {
    return runs.detail(actor.getName(), library, set, snapshot, run);
  }

  @PostMapping("/{run}/next")
  public EvaluationRunService.Step next(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @PathVariable long run,
      @Valid @RequestBody Next body) {
    return runs.next(actor.getName(), library, set, body.snapshot(), run, body.position());
  }

  @PostMapping("/{run}/cancel")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void cancel(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @PathVariable long run,
      @Valid @RequestBody Cancel body) {
    runs.cancel(actor.getName(), library, set, body.snapshot(), run);
  }
}
