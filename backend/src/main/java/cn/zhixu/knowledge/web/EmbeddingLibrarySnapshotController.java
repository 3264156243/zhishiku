package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.search.EmbeddingLibrarySnapshots;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/embedding-index/libraries/{library}/snapshots")
public class EmbeddingLibrarySnapshotController {
  private final EmbeddingLibrarySnapshots snapshots;

  public EmbeddingLibrarySnapshotController(EmbeddingLibrarySnapshots snapshots) {
    this.snapshots = snapshots;
  }

  public record Restore(@NotNull @Pattern(regexp = "[0-9a-f]{64}") String token) {}

  @GetMapping
  public List<EmbeddingLibrarySnapshots.Entry> list(Principal actor, @PathVariable long library) {
    return snapshots.list(actor.getName(), library);
  }

  @PostMapping
  public EmbeddingLibrarySnapshots.Snapshot create(Principal actor, @PathVariable long library) {
    return snapshots.create(actor.getName(), library);
  }

  @PostMapping("/{snapshot}/preview")
  public EmbeddingLibrarySnapshots.Preview preview(
      Principal actor, @PathVariable long library, @PathVariable UUID snapshot) {
    return snapshots.preview(actor.getName(), library, snapshot.toString());
  }

  @PostMapping("/{snapshot}/restore")
  public EmbeddingLibrarySnapshots.Restored restore(
      Principal actor,
      @PathVariable long library,
      @PathVariable UUID snapshot,
      @Valid @RequestBody Restore input) {
    return snapshots.restore(actor.getName(), library, snapshot.toString(), input.token());
  }

  @DeleteMapping("/{snapshot}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(Principal actor, @PathVariable long library, @PathVariable UUID snapshot) {
    snapshots.delete(actor.getName(), library, snapshot.toString());
  }
}
