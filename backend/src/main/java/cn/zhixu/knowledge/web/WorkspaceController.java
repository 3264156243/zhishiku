package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.notification.WorkspaceSignals;
import java.security.Principal;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/workspace")
public class WorkspaceController {
  private final WorkspaceSignals signals;

  public WorkspaceController(WorkspaceSignals signals) {
    this.signals = signals;
  }

  @GetMapping("/signals")
  public WorkspaceSignals.Result get(
      Principal actor, @RequestParam(required = false) String cursor) {
    return signals.get(actor.getName(), cursor);
  }

  @PostMapping("/notifications/{key}/read")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void read(
      Principal actor, @PathVariable String key, @RequestParam(required = false) String cursor) {
    signals.markRead(actor.getName(), key, cursor);
  }
}
