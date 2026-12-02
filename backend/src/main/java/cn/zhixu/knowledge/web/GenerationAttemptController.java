package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.conversation.GenerationAttemptService;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/conversations/{conversation}/generations")
public class GenerationAttemptController {
  private final GenerationAttemptService service;

  public GenerationAttemptController(GenerationAttemptService service) {
    this.service = service;
  }

  @GetMapping
  public Object history(Principal actor, @PathVariable long conversation) {
    return service.history(actor.getName(), conversation);
  }

  @PostMapping("/{requestKey}/cancel")
  public Object cancel(
      Principal actor, @PathVariable long conversation, @PathVariable String requestKey) {
    return service.cancel(actor.getName(), conversation, requestKey);
  }
}
