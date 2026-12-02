package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.integration.ConnectorService;
import java.security.Principal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/connectors")
public class ConnectorController {
  private final ConnectorService connectors;

  public ConnectorController(ConnectorService connectors) {
    this.connectors = connectors;
  }

  @GetMapping
  public ConnectorService.Status status(Principal principal) {
    return connectors.status(principal.getName());
  }

  @GetMapping("/runs")
  public ConnectorService.History history(
      Principal principal,
      @RequestParam(name = "limit", defaultValue = "20") int limit,
      @RequestParam(name = "before", required = false) Long before) {
    return connectors.history(principal.getName(), limit, before);
  }

  @PostMapping("/sync")
  public ConnectorService.Result sync(Principal principal) {
    return connectors.sync(principal.getName());
  }
}
