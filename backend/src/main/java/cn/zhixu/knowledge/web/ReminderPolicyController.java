package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.notification.ReminderPolicyService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.security.Principal;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class ReminderPolicyController {
  private final ReminderPolicyService policies;

  public ReminderPolicyController(ReminderPolicyService policies) {
    this.policies = policies;
  }

  public record Update(
      @NotNull Boolean enabled,
      @NotNull @Min(0) @Max(365) Integer advanceDays,
      @NotNull @Min(0) Long policyVersion) {
    @com.fasterxml.jackson.annotation.JsonCreator(
        mode = com.fasterxml.jackson.annotation.JsonCreator.Mode.DELEGATING)
    public static Update parse(com.fasterxml.jackson.databind.JsonNode input) {
      if (input == null
          || !input.isObject()
          || !input.path("enabled").isBoolean()
          || !input.path("advanceDays").isIntegralNumber()
          || !input.path("advanceDays").canConvertToInt()
          || !input.path("policyVersion").isIntegralNumber()
          || !input.path("policyVersion").canConvertToLong())
        throw new cn.zhixu.knowledge.common.ApiException(400, "请提供提醒开关、整数天数和整数版本号");
      return new Update(
          input.get("enabled").booleanValue(),
          input.get("advanceDays").intValue(),
          input.get("policyVersion").longValue());
    }
  }

  @GetMapping("/governance-todos/policies")
  public Object list(Principal actor) {
    return policies.list(actor.getName());
  }

  @GetMapping("/libraries/{id}/reminder-policy")
  public Object read(Principal actor, @PathVariable long id) {
    return policies.read(actor.getName(), id);
  }

  @PutMapping("/libraries/{id}/reminder-policy")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void save(Principal actor, @PathVariable long id, @Valid @RequestBody Update input) {
    policies.save(actor.getName(), id, input.enabled(), input.advanceDays(), input.policyVersion());
  }
}
