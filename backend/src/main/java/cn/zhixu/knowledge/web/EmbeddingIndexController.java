package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.search.EmbeddingJobService;
import cn.zhixu.knowledge.search.EmbeddingMigrationProbe;
import cn.zhixu.knowledge.search.EmbeddingMigrationService;
import cn.zhixu.knowledge.search.EmbeddingSnapshotService;
import cn.zhixu.knowledge.search.HybridAnswerRetrieval;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import java.security.Principal;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/embedding-index")
public class EmbeddingIndexController {
  private final HybridAnswerRetrieval retrieval;
  private final EmbeddingJobService jobs;
  private final EmbeddingSnapshotService snapshots;
  private final EmbeddingMigrationService migrations;
  private final EmbeddingMigrationProbe migrationProbe;

  public EmbeddingIndexController(
      HybridAnswerRetrieval retrieval,
      EmbeddingJobService jobs,
      EmbeddingSnapshotService snapshots,
      EmbeddingMigrationService migrations,
      EmbeddingMigrationProbe migrationProbe) {
    this.retrieval = retrieval;
    this.jobs = jobs;
    this.snapshots = snapshots;
    this.migrations = migrations;
    this.migrationProbe = migrationProbe;
  }

  public record MigrationTargetChange(
      @NotNull @PositiveOrZero Long version,
      @NotNull @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._:/@+\\-]{0,119}") String model,
      @NotNull @Min(128) @Max(4096) Integer dimensions,
      @Pattern(regexp = "[a-z][a-z0-9-]{0,63}") String provider) {}

  @GetMapping("/libraries/{id}/migration-target")
  public EmbeddingMigrationService.Configuration migrationTarget(
      Principal actor, @PathVariable long id) {
    return migrations.configuration(actor.getName(), id);
  }

  @PutMapping("/libraries/{id}/migration-target")
  public EmbeddingMigrationService.Configuration migrationTarget(
      Principal actor, @PathVariable long id, @Valid @RequestBody MigrationTargetChange change) {
    return migrations.save(
        actor.getName(),
        id,
        change.version(),
        change.provider(),
        change.model(),
        change.dimensions());
  }

  @GetMapping("/libraries/{id}/migration-target/revisions")
  public EmbeddingMigrationService.RevisionPage migrationHistory(
      Principal actor, @PathVariable long id, @RequestParam(required = false) Long before) {
    return migrations.history(actor.getName(), id, before);
  }

  @PostMapping("/libraries/{id}/migration-target/preview")
  public EmbeddingMigrationService.Preview migrationPreview(
      Principal actor, @PathVariable long id, @Valid @RequestBody JobChange change) {
    return migrations.preview(actor.getName(), id, change.version());
  }

  @PostMapping("/libraries/{id}/migration-target/probe")
  public EmbeddingMigrationService.Probe migrationProbe(
      Principal actor, @PathVariable long id, @Valid @RequestBody JobChange change) {
    return migrationProbe.check(actor.getName(), id, change.version());
  }

  @GetMapping("/documents/{id}/snapshots")
  public java.util.List<EmbeddingSnapshotService.Snapshot> snapshots(
      Principal actor, @PathVariable long id) {
    return snapshots.list(actor.getName(), id);
  }

  @PostMapping("/documents/{id}/snapshots")
  public EmbeddingSnapshotService.Snapshot snapshot(
      Principal actor, @PathVariable long id, @Valid @RequestBody Revision revision) {
    return snapshots.create(actor.getName(), id, revision.change());
  }

  @PostMapping("/documents/{id}/snapshots/{snapshot}/preview")
  public EmbeddingSnapshotService.Preview preview(
      Principal actor,
      @PathVariable long id,
      @PathVariable String snapshot,
      @Valid @RequestBody Revision revision) {
    return snapshots.preview(actor.getName(), id, snapshot, revision.change());
  }

  @DeleteMapping("/documents/{id}/snapshots/{snapshot}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteSnapshot(
      Principal actor,
      @PathVariable long id,
      @PathVariable String snapshot,
      @Valid @RequestBody Revision revision) {
    snapshots.delete(actor.getName(), id, snapshot, revision.change());
  }

  public record Restore(
      @NotNull @PositiveOrZero Long documentVersion,
      @Pattern(regexp = "legacy|[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}") String buildId,
      @NotNull @Pattern(regexp = "[0-9a-f]{64}") String token) {}

  @PostMapping("/documents/{id}/snapshots/{snapshot}/restore")
  public HybridAnswerRetrieval.Indexed restore(
      Principal actor,
      @PathVariable long id,
      @PathVariable String snapshot,
      @Valid @RequestBody Restore change) {
    return snapshots.restore(
        actor.getName(),
        id,
        snapshot,
        new HybridAnswerRetrieval.IndexChange(change.documentVersion(), change.buildId()),
        change.token());
  }

  @GetMapping
  public HybridAnswerRetrieval.Status status(Principal actor) {
    return retrieval.status(actor.getName());
  }

  public record PolicyChange(boolean enabled, @NotNull @PositiveOrZero Long version) {}

  public record JobChange(@NotNull @PositiveOrZero Long version) {}

  @GetMapping("/libraries/{id}/policy")
  public EmbeddingJobService.Policy policy(Principal actor, @PathVariable long id) {
    return jobs.policy(actor.getName(), id);
  }

  @PutMapping("/libraries/{id}/policy")
  public EmbeddingJobService.Policy policy(
      Principal actor, @PathVariable long id, @Valid @RequestBody PolicyChange change) {
    return jobs.policy(actor.getName(), id, change.enabled(), change.version());
  }

  @GetMapping("/libraries/{id}/jobs")
  public java.util.List<EmbeddingJobService.Job> jobs(Principal actor, @PathVariable long id) {
    return jobs.list(actor.getName(), id);
  }

  @PostMapping("/documents/{id}/jobs")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public EmbeddingJobService.Job enqueue(
      Principal actor, @PathVariable long id, @Valid @RequestBody Revision revision) {
    return jobs.enqueue(actor.getName(), id, revision.change());
  }

  @PostMapping("/documents/{id}/jobs/{action:retry|cancel}")
  public EmbeddingJobService.Job change(
      Principal actor,
      @PathVariable long id,
      @PathVariable String action,
      @Valid @RequestBody JobChange change) {
    return jobs.change(actor.getName(), id, change.version(), action.equals("retry"));
  }

  public record Revision(
      @NotNull @PositiveOrZero Long documentVersion,
      @Pattern(regexp = "legacy|[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}") String buildId) {
    HybridAnswerRetrieval.IndexChange change() {
      return new HybridAnswerRetrieval.IndexChange(documentVersion, buildId);
    }
  }

  @GetMapping("/documents/{id}")
  public HybridAnswerRetrieval.DocumentIndex document(Principal actor, @PathVariable long id) {
    return retrieval.documentIndex(actor.getName(), id);
  }

  @GetMapping("/documents/{id}/publications")
  public HybridAnswerRetrieval.PublicationPage publications(
      Principal actor, @PathVariable long id, @RequestParam(required = false) Long before) {
    return retrieval.publications(actor.getName(), id, before);
  }

  @DeleteMapping("/documents/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void remove(
      Principal actor, @PathVariable long id, @Valid @RequestBody Revision revision) {
    retrieval.remove(actor.getName(), id, revision.change());
  }

  @PostMapping("/documents/{id}")
  public HybridAnswerRetrieval.Indexed index(
      Principal actor,
      @PathVariable long id,
      @Valid @RequestBody(required = false) Revision revision) {
    return retrieval.index(actor.getName(), id, revision == null ? null : revision.change());
  }
}
