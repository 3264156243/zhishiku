package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.ReviewQueue;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class ReviewQueueController {
  private final ReviewQueue reviews;

  public ReviewQueueController(ReviewQueue reviews) {
    this.reviews = reviews;
  }

  @GetMapping("/reviews")
  public ReviewQueue.Page list(
      Principal actor,
      @RequestParam(defaultValue = "incoming") String view,
      @RequestParam(defaultValue = "9223372036854775807") long before) {
    return reviews.list(actor.getName(), view, before);
  }

  @GetMapping("/documents/{document}/review-guidance")
  public ReviewQueue.Guidance guidance(
      Principal actor,
      @PathVariable long document,
      @RequestParam(defaultValue = "0") long revision) {
    return reviews.guidance(actor.getName(), document, revision);
  }
}
