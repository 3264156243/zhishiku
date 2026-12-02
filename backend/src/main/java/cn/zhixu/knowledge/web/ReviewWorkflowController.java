package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.ReviewWorkflowService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/documents/{document}/review-workflow")
public class ReviewWorkflowController {
  private final ReviewWorkflowService service;

  public ReviewWorkflowController(ReviewWorkflowService service) {
    this.service = service;
  }

  public record Transfer(
      @NotNull @PositiveOrZero Long sourceVersion,
      @NotNull @PositiveOrZero Long assignmentVersion,
      @Positive Long reviewerId,
      @NotBlank @Size(max = 500) String reason) {}

  @GetMapping
  public Object state(
      Principal actor,
      @PathVariable long document,
      @RequestParam(defaultValue = "0") long revision) {
    return service.state(actor.getName(), document, revision);
  }

  @GetMapping("/reviewers")
  public Object reviewers(
      Principal actor,
      @PathVariable long document,
      @RequestParam(defaultValue = "0") long revision,
      @RequestParam(defaultValue = "") String q) {
    return service.reviewers(actor.getName(), document, revision, q);
  }

  @GetMapping("/history")
  public Object history(
      Principal actor,
      @PathVariable long document,
      @RequestParam(defaultValue = "0") long revision,
      @RequestParam(defaultValue = "9223372036854775807") long before) {
    return service.history(actor.getName(), document, revision, before);
  }

  @PostMapping("/transfer")
  public Object transfer(
      Principal actor,
      @PathVariable long document,
      @RequestParam(defaultValue = "0") long revision,
      @Valid @RequestBody Transfer request) {
    return service.transfer(
        actor.getName(),
        document,
        revision,
        request.sourceVersion(),
        request.assignmentVersion(),
        request.reviewerId(),
        request.reason());
  }
}
