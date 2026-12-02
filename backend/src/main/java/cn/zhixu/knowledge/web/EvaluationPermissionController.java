package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.EvaluationPermissionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class EvaluationPermissionController {
  private static final String RUN =
      "/libraries/{library}/evaluation-sets/{set}/runs/{run}/permission-trials";
  private static final String INBOX = "/evaluation-permission-tasks";
  private final EvaluationPermissionService service;

  public record Assign(
      @NotNull @Positive Long snapshot,
      @NotNull @Min(1) @Max(100) Integer position,
      @NotBlank @Size(max = 64) String tester,
      @Positive Long documentId,
      @PositiveOrZero Long documentVersion) {}

  public record Created(long id) {}

  public record Snapshot(@NotNull @Positive Long snapshot) {}

  public EvaluationPermissionController(EvaluationPermissionService service) {
    this.service = service;
  }

  @GetMapping(RUN)
  public List<EvaluationPermissionService.Trial> trials(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @PathVariable long run,
      @RequestParam long snapshot) {
    return service.trials(actor.getName(), library, set, snapshot, run);
  }

  @GetMapping(RUN + "/targets")
  public List<EvaluationPermissionService.Target> targets(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @PathVariable long run,
      @RequestParam long snapshot,
      @RequestParam int position) {
    return service.targets(actor.getName(), library, set, snapshot, run, position);
  }

  @PostMapping(RUN)
  public Created assign(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @PathVariable long run,
      @Valid @RequestBody Assign body) {
    return new Created(
        service.assign(
            actor.getName(),
            library,
            set,
            body.snapshot(),
            run,
            body.position(),
            body.tester(),
            body.documentId(),
            body.documentVersion()));
  }

  @PostMapping(RUN + "/{id}/withdraw")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void withdraw(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @PathVariable long run,
      @PathVariable long id,
      @Valid @RequestBody Snapshot body) {
    service.withdraw(actor.getName(), library, set, body.snapshot(), run, id);
  }

  @GetMapping(INBOX)
  public List<EvaluationPermissionService.Task> inbox(
      Principal actor, @RequestParam(defaultValue = "9223372036854775807") long before) {
    return service.inbox(actor.getName(), before);
  }

  @PostMapping(INBOX + "/{id}/execute")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void execute(Principal actor, @PathVariable long id) {
    service.execute(actor.getName(), id);
  }
}
