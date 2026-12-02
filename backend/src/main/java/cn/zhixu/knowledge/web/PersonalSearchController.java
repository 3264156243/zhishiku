package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.search.PersonalSearchService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/search")
public class PersonalSearchController {
  private final PersonalSearchService service;

  public PersonalSearchController(PersonalSearchService service) {
    this.service = service;
  }

  public record Remember(
      @NotBlank @Size(max = 512) String query,
      @NotBlank String mode,
      @Positive Long libraryId,
      @Size(max = 100) List<@NotNull @Positive Long> libraryIds) {}

  @GetMapping("/history")
  public Object history(
      Principal p,
      HttpServletRequest request,
      @RequestParam(defaultValue = "false") boolean includeSemantic) {
    for (var entry : request.getParameterMap().entrySet())
      if (!entry.getKey().equals("includeSemantic") || entry.getValue().length != 1)
        throw new ApiException(400, "搜索历史参数无效");
    return service.history(p.getName(), includeSemantic);
  }

  @PostMapping("/history")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void remember(Principal p, @Valid @RequestBody Remember r) {
    if (r.libraryId() != null && r.libraryIds() != null)
      throw new ApiException(400, "请只指定一个搜索范围字段");
    if (r.libraryIds() == null) service.remember(p.getName(), r.query(), r.mode(), r.libraryId());
    else service.rememberScope(p.getName(), r.query(), r.mode(), r.libraryIds());
  }

  @DeleteMapping("/history")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void clear(Principal p) {
    service.clearHistory(p.getName(), null);
  }

  @DeleteMapping("/history/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(Principal p, @PathVariable long id) {
    service.clearHistory(p.getName(), id);
  }

  @GetMapping("/favorites")
  public Object favorites(Principal p, HttpServletRequest request) {
    requireNoParameters(request);
    return service.favorites(p.getName());
  }

  @PutMapping("/favorites/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void favorite(Principal p, @PathVariable long id) {
    service.favorite(p.getName(), id);
  }

  @DeleteMapping("/favorites/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void remove(Principal p, @PathVariable long id) {
    service.removeFavorite(p.getName(), id);
  }

  @DeleteMapping("/favorites")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void clearFavorites(Principal p) {
    service.removeFavorite(p.getName(), null);
  }

  private static void requireNoParameters(HttpServletRequest request) {
    if (!request.getParameterMap().isEmpty()) throw new ApiException(400, "个人记录接口不接受查询参数");
  }

  @GetMapping("/suggestions")
  public Object suggestions(
      Principal p,
      @RequestParam(defaultValue = "") String q,
      @RequestParam(required = false) Long libraryId,
      @RequestParam(required = false) List<Long> libraryIds,
      HttpServletRequest request) {
    for (var parameter : request.getParameterMap().entrySet()) {
      if (!List.of("q", "libraryId", "libraryIds").contains(parameter.getKey())
          || !parameter.getKey().equals("libraryIds") && parameter.getValue().length != 1)
        throw new ApiException(400, "搜索建议参数无效");
    }
    if (libraryId != null && libraryIds != null) throw new ApiException(400, "请只指定一个知识库范围");
    var result =
        libraryIds != null
            ? service.suggestionsSelected(p.getName(), q, libraryIds)
            : service.suggestions(p.getName(), q, libraryId);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
  }
}
