package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.KnowledgeStatisticsService;
import jakarta.servlet.http.HttpServletRequest;
import java.security.Principal;
import java.util.Set;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/statistics")
public class KnowledgeStatisticsController {
  private final KnowledgeStatisticsService statistics;

  public KnowledgeStatisticsController(KnowledgeStatisticsService statistics) {
    this.statistics = statistics;
  }

  private void params(HttpServletRequest request, Set<String> allowed) {
    request
        .getParameterMap()
        .forEach(
            (key, values) -> {
              if (!allowed.contains(key) || values.length != 1)
                throw new ApiException(400, "统计请求参数无效");
            });
  }

  @GetMapping("/libraries")
  public Object libraries(
      Principal actor,
      @RequestParam(defaultValue = "") String q,
      @RequestParam(defaultValue = "9223372036854775807") long before,
      HttpServletRequest request) {
    params(request, Set.of("q", "before"));
    return statistics.libraries(actor.getName(), q, before);
  }

  @GetMapping("/assets")
  public Object assets(
      Principal actor,
      @RequestParam(required = false) Long libraryId,
      @RequestParam(defaultValue = "30") int days,
      HttpServletRequest request) {
    params(request, Set.of("libraryId", "days"));
    return statistics.assets(actor.getName(), libraryId, days);
  }

  @GetMapping("/usage")
  public Object usage(
      Principal actor,
      @RequestParam(required = false) Long libraryId,
      @RequestParam(defaultValue = "30") int days,
      HttpServletRequest request) {
    params(request, Set.of("libraryId", "days"));
    return statistics.usage(actor.getName(), libraryId, days);
  }
}
