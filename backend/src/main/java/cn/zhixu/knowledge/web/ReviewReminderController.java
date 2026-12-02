package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.ReviewReminderService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.PositiveOrZero;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/documents/{document}/review-reminder")
public class ReviewReminderController {
  private final ReviewReminderService service;

  public ReviewReminderController(ReviewReminderService service) {
    this.service = service;
  }

  public record Request(@jakarta.validation.constraints.NotNull @PositiveOrZero Long version) {}

  @GetMapping
  public Object info(
      Principal actor,
      @PathVariable long document,
      @RequestParam(defaultValue = "0") long revision) {
    return service.info(actor.getName(), document, revision);
  }

  @PostMapping
  public Object remind(
      Principal actor,
      @PathVariable long document,
      @RequestParam(defaultValue = "0") long revision,
      @Valid @RequestBody Request request) {
    return service.remind(actor.getName(), document, revision, request.version());
  }
}
