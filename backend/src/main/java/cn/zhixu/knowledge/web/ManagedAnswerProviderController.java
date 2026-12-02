package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.model.ManagedAnswerProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/answer-provider")
public class ManagedAnswerProviderController {
  private final ManagedAnswerProvider provider;

  public ManagedAnswerProviderController(ManagedAnswerProvider provider) {
    this.provider = provider;
  }

  public record Configuration(
      @NotNull @PositiveOrZero Long version,
      @NotBlank @Size(max = 300) String baseUrl,
      @NotBlank @Size(max = 40) String model,
      @Positive Long libraryId,
      @Size(min = 1, max = 100) List<@NotNull @Positive Long> libraryIds,
      @Size(max = 512) String apiKey) {}

  public record Version(@NotNull @PositiveOrZero Long version) {}

  public record Activation(@NotNull @PositiveOrZero Long version, @NotNull Boolean enabled) {}

  @GetMapping
  public ManagedAnswerProvider.State get(Principal actor) {
    return provider.get(actor.getName());
  }

  @PutMapping
  public ManagedAnswerProvider.State save(Principal actor, @Valid @RequestBody Configuration body) {
    if ((body.libraryId() == null) == (body.libraryIds() == null))
      throw new cn.zhixu.knowledge.common.ApiException(400, "请选择有效的模型授权知识库");
    return provider.saveScope(
        actor.getName(),
        body.version(),
        body.baseUrl(),
        body.model().strip(),
        body.libraryIds() == null ? List.of(body.libraryId()) : body.libraryIds(),
        body.apiKey());
  }

  @PostMapping("/test")
  public ManagedAnswerProvider.State test(Principal actor, @Valid @RequestBody Version body) {
    return provider.test(actor.getName(), body.version());
  }

  @PostMapping("/activation")
  public ManagedAnswerProvider.State activate(
      Principal actor, @Valid @RequestBody Activation body) {
    return provider.enable(actor.getName(), body.version(), body.enabled());
  }
}
