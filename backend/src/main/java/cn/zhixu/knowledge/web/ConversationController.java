package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.conversation.ConversationService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.Principal;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/conversations")
public class ConversationController {
  private final ConversationService service;
  private final cn.zhixu.knowledge.conversation.WebConversationService web;

  public ConversationController(
      ConversationService service, cn.zhixu.knowledge.conversation.WebConversationService web) {
    this.service = service;
    this.web = web;
  }

  public record Create(@Positive long libraryId, @NotBlank @Size(max = 200) String title) {}

  public record ScopedCreate(
      @NotNull @Size(max = 100) List<@NotNull @Positive Long> libraryIds,
      @NotBlank @Size(max = 200) String title) {}

  public record Update(
      @PositiveOrZero long version,
      @NotBlank @Size(max = 200) String title,
      @NotBlank String state) {}

  public record Send(
      @PositiveOrZero long version,
      @NotBlank String requestId,
      @NotBlank @Size(max = 512) String question) {}

  public record Retry(@PositiveOrZero long version, @NotBlank String requestId) {}

  @GetMapping
  public Object list(Principal p) {
    return service.list(p.getName());
  }

  @GetMapping("/model")
  public ConversationService.ModelStatus model(
      Principal p, @RequestParam @Positive long libraryId) {
    return service.modelStatus(p.getName(), libraryId);
  }

  @PostMapping
  public Object create(Principal p, @Valid @RequestBody Create r) {
    return service.create(p.getName(), r.libraryId(), r.title());
  }

  @PostMapping("/scoped")
  public Object createScoped(Principal p, @Valid @RequestBody ScopedCreate r) {
    return service.createScoped(p.getName(), r.libraryIds(), r.title());
  }

  @GetMapping("/{id}")
  public Object detail(Principal p, @PathVariable long id) {
    return service.detail(p.getName(), id);
  }

  @PutMapping("/{id}")
  public Object update(Principal p, @PathVariable long id, @Valid @RequestBody Update r) {
    return service.update(p.getName(), id, r.version(), r.title(), r.state());
  }

  @PostMapping("/{id}/turns")
  public Object send(
      Principal p, @PathVariable long id, @Valid @RequestBody Send r, HttpServletRequest request) {
    return web.send(p.getName(), id, r.version(), r.requestId(), r.question(), null, request);
  }

  @PostMapping("/{id}/turns/{turn}/retry")
  public Object retry(
      Principal p,
      @PathVariable long id,
      @PathVariable long turn,
      @Valid @RequestBody Retry r,
      HttpServletRequest request) {
    return web.send(p.getName(), id, r.version(), r.requestId(), null, turn, request);
  }

  @GetMapping("/{id}/turns/{turn}/citations/{index}")
  public Object citation(
      Principal p, @PathVariable long id, @PathVariable long turn, @PathVariable int index) {
    return service.citation(p.getName(), id, turn, index);
  }

  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(Principal p, @PathVariable long id) {
    service.delete(p.getName(), id);
  }

  @DeleteMapping
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void clear(Principal p) {
    service.delete(p.getName(), null);
  }

  @GetMapping("/{id}/export")
  public void export(
      Principal p,
      @PathVariable long id,
      @RequestParam long version,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    service.export(
        p.getName(), id, version, DownloadResponse.target(response), sourceOrigin(request));
  }

  private static String sourceOrigin(HttpServletRequest request) {
    // A same-host referrer preserves the browser's HTTPS origin behind a TLS proxy.
    String referrer = request.getHeader("Referer");
    if (referrer != null) {
      try {
        URI source = URI.create(referrer);
        int port = source.getPort();
        if (port == -1) port = "https".equals(source.getScheme()) ? 443 : 80;
        if (("https".equals(source.getScheme()) || "http".equals(source.getScheme()))
            && request.getServerName().equalsIgnoreCase(source.getHost())
            && port == request.getServerPort()
            && source.getRawUserInfo() == null) {
          return new URI(
                  source.getScheme(), null, source.getHost(), source.getPort(), null, null, null)
              .toASCIIString();
        }
      } catch (IllegalArgumentException | URISyntaxException ignored) {
        // Use the servlet origin if the supplied referrer is missing or malformed.
      }
    }
    try {
      int port = request.getServerPort();
      String scheme = request.isSecure() ? "https" : "http";
      if (("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80))
        port = -1;
      return new URI(scheme, null, request.getServerName(), port, null, null, null).toASCIIString();
    } catch (URISyntaxException invalidHost) {
      throw new cn.zhixu.knowledge.common.ApiException(400, "无法识别当前站点地址");
    }
  }
}
