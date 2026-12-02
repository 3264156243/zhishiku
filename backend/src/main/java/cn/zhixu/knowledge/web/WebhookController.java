package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.integration.WebhookService;
import com.fasterxml.jackson.databind.JsonNode;
import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/webhooks/{libraryId}")
public class WebhookController {
  private final WebhookService webhooks;

  public WebhookController(WebhookService webhooks) {
    this.webhooks = webhooks;
  }

  @GetMapping
  public WebhookService.Subscription subscription(Principal p, @PathVariable long libraryId) {
    return webhooks.subscription(p.getName(), libraryId);
  }

  @PutMapping(consumes = "application/json")
  public WebhookService.Subscription configure(
      Principal p, @PathVariable long libraryId, @RequestBody JsonNode body) {
    var version = body.path("version");
    var enabled = body.path("enabled");
    if (!body.isObject()
        || body.size() != 2
        || !enabled.isBoolean()
        || !version.isIntegralNumber()
        || !version.canConvertToLong()
        || version.longValue() < 0) throw new ApiException(400, "请提供布尔值enabled和非负整数version");
    return webhooks.configure(p.getName(), libraryId, enabled.booleanValue(), version.longValue());
  }

  @GetMapping("/deliveries")
  public List<WebhookService.Delivery> deliveries(Principal p, @PathVariable long libraryId) {
    return webhooks.recent(p.getName(), libraryId);
  }

  @PostMapping("/deliveries/{eventId}/retry")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void retry(Principal p, @PathVariable long libraryId, @PathVariable UUID eventId) {
    webhooks.retry(p.getName(), libraryId, eventId);
  }
}
