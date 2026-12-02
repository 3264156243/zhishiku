package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.EvaluationSetService;
import cn.zhixu.knowledge.content.EvaluationSetService.Reference;
import cn.zhixu.knowledge.content.EvaluationSetService.Scenario;
import cn.zhixu.knowledge.content.KnowledgeGapService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/libraries/{library}")
public class KnowledgeQualityController {
  public record CreateSet(@NotBlank @Size(max = 100) String name) {}

  public record Version(@NotNull @PositiveOrZero Long version) {}

  public record SaveQuestion(
      @NotNull @PositiveOrZero Long version,
      @NotBlank @Size(max = 256) String question,
      @NotNull Scenario scenario,
      @Size(max = 2000) String expectedAnswer,
      @NotNull @Size(max = 5) List<Reference> evidence) {}

  public record SubmitGap(
      @NotBlank @Size(max = 36) String requestId,
      @NotBlank @Size(max = 100) String summary,
      @NotBlank @Size(max = 1000) String description) {}

  public record DecideGap(
      @NotNull @PositiveOrZero Long version,
      @NotBlank @Size(max = 16) String status,
      @Size(max = 500) String decision) {}

  private static final String FIRST = "9223372036854775807";
  private final EvaluationSetService sets;
  private final KnowledgeGapService gaps;

  public KnowledgeQualityController(EvaluationSetService sets, KnowledgeGapService gaps) {
    this.sets = sets;
    this.gaps = gaps;
  }

  @GetMapping("/evaluation-sets")
  public Object sets(
      Principal actor,
      @PathVariable long library,
      @RequestParam(defaultValue = FIRST) long before) {
    return sets.list(actor.getName(), library, before);
  }

  @PostMapping("/evaluation-sets")
  public Object create(
      Principal actor, @PathVariable long library, @Valid @RequestBody CreateSet body) {
    return sets.create(actor.getName(), library, body.name());
  }

  @GetMapping("/evaluation-sets/{id}")
  public Object detail(
      Principal actor,
      @PathVariable long library,
      @PathVariable long id,
      @RequestParam(defaultValue = "0") long snapshot) {
    return sets.detail(actor.getName(), library, id, snapshot);
  }

  @GetMapping("/evaluation-sets/{id}/versions")
  public Object history(
      Principal actor,
      @PathVariable long library,
      @PathVariable long id,
      @RequestParam(defaultValue = FIRST) long before) {
    return sets.history(actor.getName(), library, id, before);
  }

  @PutMapping("/evaluation-sets/{id}/questions/{position}")
  public Object question(
      Principal actor,
      @PathVariable long library,
      @PathVariable long id,
      @PathVariable int position,
      @Valid @RequestBody SaveQuestion body) {
    return sets.save(
        actor.getName(),
        library,
        id,
        position,
        body.version(),
        body.question(),
        body.scenario(),
        body.expectedAnswer(),
        body.evidence());
  }

  @DeleteMapping("/evaluation-sets/{id}/questions/{position}")
  public Object remove(
      Principal actor,
      @PathVariable long library,
      @PathVariable long id,
      @PathVariable int position,
      @RequestParam long version) {
    return sets.remove(actor.getName(), library, id, position, version);
  }

  @PostMapping("/evaluation-sets/{id}/freeze")
  public Object freeze(
      Principal actor,
      @PathVariable long library,
      @PathVariable long id,
      @Valid @RequestBody Version body) {
    return sets.freeze(actor.getName(), library, id, body.version());
  }

  @GetMapping("/knowledge-gaps")
  public Object gaps(
      Principal actor,
      @PathVariable long library,
      @RequestParam(defaultValue = "false") boolean inbox,
      @RequestParam(defaultValue = FIRST) long before) {
    return gaps.list(actor.getName(), library, inbox, before);
  }

  @PostMapping("/knowledge-gaps")
  public Object submit(
      Principal actor, @PathVariable long library, @Valid @RequestBody SubmitGap body) {
    return gaps.submit(
        actor.getName(), library, body.requestId(), body.summary(), body.description());
  }

  @PostMapping("/knowledge-gaps/{id}/transition")
  public Object transition(
      Principal actor,
      @PathVariable long library,
      @PathVariable long id,
      @Valid @RequestBody DecideGap body) {
    return gaps.transition(
        actor.getName(), library, id, body.version(), body.status(), body.decision());
  }
}
