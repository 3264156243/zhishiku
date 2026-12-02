package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.search.FulltextSearchService;
import cn.zhixu.knowledge.search.HybridSearchService;
import cn.zhixu.knowledge.security.WebGenerationAuthorization;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.time.*;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/search/retrieval")
public class HybridSearchController {
  private final HybridSearchService service;
  private final AccountService accounts;
  private final Clock clock;

  public HybridSearchController(HybridSearchService service, AccountService accounts, Clock clock) {
    this.service = service;
    this.accounts = accounts;
    this.clock = clock;
  }

  public record Query(
      @NotBlank @Size(max = 512) String q,
      @NotNull @Size(max = 100) List<@NotNull @Positive Long> libraryIds,
      Long folderId,
      Long tagId,
      @Min(1) int page,
      @Min(1) @Max(50) int pageSize,
      @NotNull @Pattern(regexp = "semantic|hybrid") String method,
      String fileType,
      Long authorId,
      Instant updatedFrom,
      Instant updatedBefore,
      @NotNull String sort,
      boolean includeInactive,
      boolean rerank) {}

  @PostMapping
  public Object search(
      Principal actor,
      @Valid @RequestBody Query q,
      HttpServletRequest request,
      @RequestHeader(value = "X-Statistics-Request-Id", required = false) String telemetryKey) {
    var authorization = new WebGenerationAuthorization(request, actor.getName(), accounts, clock);
    try {
      var input =
          new HybridSearchService.Input(
              q.q(),
              q.libraryIds(),
              q.folderId(),
              q.tagId(),
              q.page(),
              q.pageSize(),
              q.method(),
              new FulltextSearchService.Filters(
                  q.fileType(),
                  q.authorId(),
                  q.updatedFrom(),
                  q.updatedBefore(),
                  q.sort(),
                  q.includeInactive()),
              q.rerank());
      return ResponseEntity.ok()
          .cacheControl(CacheControl.noStore())
          .body(service.query(actor.getName(), input, authorization::verify, telemetryKey));
    } finally {
      authorization.clear();
    }
  }

  public record Verification(
      @NotNull @Size(max = 100) List<@NotNull @Positive Long> libraryIds,
      @NotNull @Size(max = 50) Map<@Positive Long, @PositiveOrZero Long> versions,
      boolean includeInactive) {}

  @PostMapping("/verify")
  public ResponseEntity<Void> verify(Principal actor, @Valid @RequestBody Verification input) {
    service.verifyPage(
        actor.getName(), input.libraryIds(), input.versions(), input.includeInactive());
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }
}
