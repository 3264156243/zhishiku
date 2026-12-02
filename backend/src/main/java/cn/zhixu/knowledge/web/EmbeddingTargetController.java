package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.search.EmbeddingTargetJobs;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.security.Principal;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/embedding-index/documents/{document}/target-jobs")
public class EmbeddingTargetController {
  private final EmbeddingTargetJobs jobs;
  private final cn.zhixu.knowledge.search.EmbeddingCandidateSwitch switching;

  public EmbeddingTargetController(
      EmbeddingTargetJobs jobs, cn.zhixu.knowledge.search.EmbeddingCandidateSwitch switching) {
    this.jobs = jobs;
    this.switching = switching;
  }

  public record Submit(
      @NotNull @PositiveOrZero Long documentVersion, @NotNull @Positive Long targetVersion) {}

  public record Change(@NotNull @PositiveOrZero Long version) {}

  public record Apply(
      @NotNull @PositiveOrZero Long generationVersion,
      @NotNull @PositiveOrZero Long documentVersion,
      @jakarta.validation.constraints.Pattern(
              regexp = "legacy|[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
          String buildId,
      @NotNull @jakarta.validation.constraints.Pattern(regexp = "[0-9a-f]{64}") String token) {}

  @PostMapping("/{id}/switch-preview")
  public cn.zhixu.knowledge.search.EmbeddingCandidateSwitch.Preview preview(
      Principal actor, @PathVariable long document, @PathVariable String id) {
    return switching.preview(actor.getName(), document, id);
  }

  @PostMapping("/{id}/apply")
  public cn.zhixu.knowledge.search.HybridAnswerRetrieval.Indexed apply(
      Principal actor,
      @PathVariable long document,
      @PathVariable String id,
      @Valid @RequestBody Apply input) {
    return switching.apply(
        actor.getName(),
        document,
        id,
        input.generationVersion(),
        input.documentVersion(),
        input.buildId(),
        input.token());
  }

  @GetMapping
  public List<EmbeddingTargetJobs.Job> list(Principal actor, @PathVariable long document) {
    return jobs.list(actor.getName(), document);
  }

  @PostMapping
  @ResponseStatus(HttpStatus.ACCEPTED)
  public EmbeddingTargetJobs.Job submit(
      Principal actor, @PathVariable long document, @Valid @RequestBody Submit input) {
    return jobs.submit(actor.getName(), document, input.documentVersion(), input.targetVersion());
  }

  @PostMapping("/{id}/{action:cancel|retry}")
  public EmbeddingTargetJobs.Job change(
      Principal actor,
      @PathVariable long document,
      @PathVariable String id,
      @PathVariable String action,
      @Valid @RequestBody Change input) {
    return jobs.change(actor.getName(), document, id, input.version(), action.equals("retry"));
  }

  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(
      Principal actor,
      @PathVariable long document,
      @PathVariable String id,
      @Valid @RequestBody Change input) {
    jobs.delete(actor.getName(), document, id, input.version());
  }
}
