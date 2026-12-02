package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.conversation.ConversationFeedbackService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/conversations/{conversation}/turns/{turn}/feedback")
public class ConversationFeedbackController {
  private final ConversationFeedbackService service;

  public ConversationFeedbackController(ConversationFeedbackService service) {
    this.service = service;
  }

  public record Save(
      @PositiveOrZero long conversationVersion,
      @PositiveOrZero long version,
      @NotBlank String rating,
      @NotBlank String issue,
      @Size(max = 4000) String comment) {}

  public record Withdraw(@PositiveOrZero long conversationVersion, @PositiveOrZero long version) {}

  @GetMapping
  public Object get(
      Principal p,
      @PathVariable long conversation,
      @PathVariable long turn,
      @RequestParam(required = false) Long before) {
    return service.get(p.getName(), conversation, turn, before);
  }

  @PutMapping
  public Object save(
      Principal p,
      @PathVariable long conversation,
      @PathVariable long turn,
      @Valid @RequestBody Save r) {
    return service.save(
        p.getName(),
        conversation,
        turn,
        r.conversationVersion(),
        r.version(),
        r.rating(),
        r.issue(),
        r.comment());
  }

  @PostMapping("/withdraw")
  public Object withdraw(
      Principal p,
      @PathVariable long conversation,
      @PathVariable long turn,
      @Valid @RequestBody Withdraw r) {
    return service.withdraw(p.getName(), conversation, turn, r.conversationVersion(), r.version());
  }
}
