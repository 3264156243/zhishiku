package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.ReaderAnnotationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/documents/{document}/annotations")
public class ReaderAnnotationController {
  private final ReaderAnnotationService service;

  public ReaderAnnotationController(ReaderAnnotationService service) {
    this.service = service;
  }

  public record Create(
      @Positive long contentRevision,
      @NotBlank @Size(max = 1200) String quote,
      @Size(max = 160) String positionLabel,
      @Min(1) @Max(100000) Integer page,
      @NotNull @Size(max = 2000) String body,
      @NotNull String color) {}

  public record Edit(
      @NotNull @PositiveOrZero Long version,
      @NotNull @Size(max = 2000) String body,
      @NotNull String color) {}

  @GetMapping
  public Object list(
      Principal actor, @PathVariable long document, @RequestParam(required = false) Long before) {
    return service.list(actor.getName(), document, before == null ? Long.MAX_VALUE : before);
  }

  @GetMapping("/{id}")
  public Object read(Principal actor, @PathVariable long document, @PathVariable long id) {
    return service.read(actor.getName(), document, id);
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public Object create(
      Principal actor, @PathVariable long document, @Valid @RequestBody Create request) {
    return service.create(
        actor.getName(),
        document,
        request.contentRevision(),
        request.quote(),
        request.positionLabel(),
        request.page(),
        request.body(),
        request.color());
  }

  @PutMapping("/{id}")
  public Object update(
      Principal actor,
      @PathVariable long document,
      @PathVariable long id,
      @Valid @RequestBody Edit request) {
    return service.update(
        actor.getName(), document, id, request.version(), request.body(), request.color());
  }

  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(
      Principal actor,
      @PathVariable long document,
      @PathVariable long id,
      @RequestParam long version) {
    service.delete(actor.getName(), document, id, version);
  }
}
