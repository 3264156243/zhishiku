package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class DocumentPurgeController {
  private final DocumentPurgeService purges;
  private final PurgeObjectCleanup cleanup;
  private final PurgeLedgerStatusService ledger;

  public DocumentPurgeController(
      DocumentPurgeService purges, PurgeObjectCleanup cleanup, PurgeLedgerStatusService ledger) {
    this.purges = purges;
    this.cleanup = cleanup;
    this.ledger = ledger;
  }

  @GetMapping("/documents/{id}/purge/ledger")
  public Object ledger(Principal actor, @PathVariable long id) {
    return ledger.status(actor.getName(), id);
  }

  @PostMapping("/documents/{id}/purge/ledger/retry")
  public Object retryLedger(Principal actor, @PathVariable long id) {
    return ledger.retry(actor.getName(), id);
  }

  public record Request(
      @PositiveOrZero long documentVersion,
      @PositiveOrZero long holdVersion,
      @NotNull @Pattern(regexp = "[a-f0-9]{64}") String fingerprint,
      @NotNull @Pattern(regexp = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
          String requestId,
      @NotBlank @Size(max = 200) String confirmation,
      @NotBlank @Size(max = 1000) String reason) {}

  @GetMapping("/documents/{id}/purge-preview")
  public Object preview(Principal actor, @PathVariable long id) {
    return purges.preview(actor.getName(), id);
  }

  @PostMapping("/documents/{id}/purge")
  public Object purge(Principal actor, @PathVariable long id, @Valid @RequestBody Request in) {
    return purges.purge(
        actor.getName(),
        id,
        new DocumentPurgeService.Commit(
            in.documentVersion(),
            in.holdVersion(),
            in.fingerprint(),
            in.requestId(),
            in.confirmation(),
            in.reason()));
  }

  @GetMapping("/documents/{id}/purge")
  public Object receipt(Principal actor, @PathVariable long id) {
    return purges.receipt(actor.getName(), id);
  }

  @PostMapping("/documents/{id}/purge/cleanup")
  public Object retry(Principal actor, @PathVariable long id) {
    purges.receipt(actor.getName(), id);
    cleanup.next(id, true);
    return purges.receipt(actor.getName(), id);
  }

  @GetMapping("/libraries/{id}/purges")
  public Object history(
      Principal actor,
      @PathVariable long id,
      @RequestParam(defaultValue = "9223372036854775807") long before) {
    return purges.history(actor.getName(), id, before);
  }
}
