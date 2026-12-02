package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.search.FulltextSearchService;
import java.security.Principal;
import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/search")
public class SearchController {
  private final FulltextSearchService search;

  public SearchController(FulltextSearchService search) {
    this.search = search;
  }

  @GetMapping("/capabilities")
  public Object capabilities() {
    return search.capabilities();
  }

  @GetMapping("/fulltext")
  public Object fulltext(
      Principal actor,
      @RequestParam(defaultValue = "") String q,
      @RequestParam(required = false) Long libraryId,
      @RequestParam(required = false) List<Long> libraryIds,
      @RequestParam(required = false) Long folderId,
      @RequestParam(required = false) Long tagId,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int pageSize,
      @RequestParam(defaultValue = "fulltext") String mode,
      @RequestParam(required = false) String fileType,
      @RequestParam(required = false) Long authorId,
      @RequestParam(required = false) Instant updatedFrom,
      @RequestParam(required = false) Instant updatedBefore,
      @RequestParam(defaultValue = "relevance") String sort,
      @RequestParam(defaultValue = "false") boolean includeInactive,
      @RequestHeader(value = "X-Statistics-Request-Id", required = false) String telemetryKey) {
    var filters =
        new FulltextSearchService.Filters(
            fileType, authorId, updatedFrom, updatedBefore, sort, includeInactive);
    if (libraryIds != null) {
      if (libraryIds.isEmpty()
          || libraryIds.size() > 100
          || libraryId != null
          || folderId != null
          || tagId != null)
        throw new cn.zhixu.knowledge.common.ApiException(400, "请选择有效的多库范围；目录和标签筛选仅用于单库");
      return search.searchSelected(actor.getName(), q, libraryIds, page, pageSize, mode, filters);
    }
    return search.searchTracked(
        actor.getName(),
        q,
        libraryId,
        folderId,
        tagId,
        page,
        pageSize,
        mode,
        filters,
        telemetryKey);
  }

  @GetMapping("/authors")
  public Object authors(
      Principal actor,
      @RequestParam(required = false) Long libraryId,
      @RequestParam(required = false) List<Long> libraryIds,
      @RequestParam(defaultValue = "false") boolean includeInactive) {
    if (libraryIds != null) {
      if (libraryIds.isEmpty() || libraryIds.size() > 100 || libraryId != null)
        throw new cn.zhixu.knowledge.common.ApiException(400, "请选择有效的知识库范围");
      return search.authorsSelected(actor.getName(), libraryIds, includeInactive);
    }
    return search.authors(actor.getName(), libraryId, includeInactive);
  }
}
