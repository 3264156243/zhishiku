package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.notification.GovernanceTodoService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.security.Principal;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/governance-todos")
public class GovernanceTodoController {
  private final GovernanceTodoService service;

  public GovernanceTodoController(GovernanceTodoService service) {
    this.service = service;
  }

  public record Acknowledgement(
      @NotNull Instant expiresAt, @NotNull @Pattern(regexp = "DUE_SOON|EXPIRED") String stage) {}

  @GetMapping
  public Object list(
      Principal actor,
      @RequestParam(defaultValue = "pending") String state,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return service.list(actor.getName(), state, page, size);
  }

  @PostMapping("/{documentId}/acknowledge")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void acknowledge(
      Principal actor, @PathVariable long documentId, @Valid @RequestBody Acknowledgement request) {
    service.acknowledge(actor.getName(), documentId, request.expiresAt(), request.stage());
  }
}
