package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.EvaluationAnswerService;
import cn.zhixu.knowledge.content.EvaluationAnswerService.AnswerGrade;
import cn.zhixu.knowledge.content.EvaluationAnswerService.CitationGrade;
import cn.zhixu.knowledge.content.EvaluationAnswerService.GroundingGrade;
import cn.zhixu.knowledge.conversation.ConversationService.EvaluationCandidate;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/libraries/{library}/evaluation-sets/{set}/runs/{run}/answers")
public class EvaluationAnswerController {
  public record Attach(@NotNull @Positive Long snapshot, @NotNull @Positive Long turnId) {}

  public record Review(
      @NotNull @Positive Long snapshot,
      @NotNull @PositiveOrZero Long version,
      AnswerGrade answerGrade,
      GroundingGrade groundingGrade,
      Boolean refusalCorrect,
      @NotNull @Size(max = 50) List<@NotNull CitationGrade> citations,
      @Size(max = 500) String note) {}

  private final EvaluationAnswerService answers;

  public EvaluationAnswerController(EvaluationAnswerService answers) {
    this.answers = answers;
  }

  @GetMapping
  public EvaluationAnswerService.Summary summary(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @PathVariable long run,
      @RequestParam long snapshot) {
    return answers.summary(actor.getName(), library, set, snapshot, run);
  }

  @GetMapping("/{position}")
  public EvaluationAnswerService.Detail detail(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @PathVariable long run,
      @PathVariable int position,
      @RequestParam long snapshot) {
    return answers.detail(actor.getName(), library, set, snapshot, run, position);
  }

  @GetMapping("/{position}/candidates")
  public List<EvaluationCandidate> candidates(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @PathVariable long run,
      @PathVariable int position,
      @RequestParam long snapshot) {
    return answers.candidates(actor.getName(), library, set, snapshot, run, position);
  }

  @PostMapping("/{position}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void attach(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @PathVariable long run,
      @PathVariable int position,
      @Valid @RequestBody Attach body) {
    answers.attach(actor.getName(), library, set, body.snapshot(), run, position, body.turnId());
  }

  @PutMapping("/{position}/review")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void review(
      Principal actor,
      @PathVariable long library,
      @PathVariable long set,
      @PathVariable long run,
      @PathVariable int position,
      @Valid @RequestBody Review body) {
    answers.review(
        actor.getName(),
        library,
        set,
        body.snapshot(),
        run,
        position,
        body.version(),
        body.answerGrade(),
        body.groundingGrade(),
        body.refusalCorrect(),
        body.citations(),
        body.note());
  }
}
