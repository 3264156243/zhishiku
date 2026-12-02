package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.RecycleReviewService;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
public class RecycleReviewController {
  private final RecycleReviewService reviews;

  public RecycleReviewController(RecycleReviewService reviews) {
    this.reviews = reviews;
  }

  @GetMapping("/api/documents/{id}/recycle-review")
  public Object review(
      Principal actor, @PathVariable long id, jakarta.servlet.http.HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    return reviews.review(actor.getName(), id);
  }
}
