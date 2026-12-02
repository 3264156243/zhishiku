package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.integration.ApiCredentialPrincipal;
import cn.zhixu.knowledge.integration.OpenConversationService;
import cn.zhixu.knowledge.integration.OpenKnowledgeService;
import cn.zhixu.knowledge.integration.OpenKnowledgeWriteService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collections;
import java.util.Set;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

@RestController
@RequestMapping("/api/open")
public class OpenKnowledgeController {
  public record Envelope(Object data, String apiVersion) {
    Envelope(Object data) {
      this(data, "v1");
    }
  }

  private final OpenKnowledgeService service;
  private final OpenKnowledgeWriteService writes;
  private final OpenConversationService conversations;

  public OpenKnowledgeController(
      OpenKnowledgeService service,
      OpenKnowledgeWriteService writes,
      OpenConversationService conversations) {
    this.service = service;
    this.writes = writes;
    this.conversations = conversations;
  }

  private String requestKey(HttpServletRequest request) {
    var values = Collections.list(request.getHeaders("Idempotency-Key"));
    if (values.size() != 1) throw new ApiException(400, "请提供唯一的Idempotency-Key请求头");
    return values.getFirst();
  }

  @PostMapping({
    "/v1/libraries/{libraryId}/documents",
    "/v1/libraries/{libraryId}/documents/{documentId}/transition",
    "/v1/libraries/{libraryId}/conversations",
    "/v1/libraries/{libraryId}/conversations/{conversationId}/turns"
  })
  public Object unsupportedWriteContentType() {
    throw new ApiException(415, "上传需使用multipart/form-data，其他写入需使用application/json");
  }

  @PostMapping(value = "/v1/libraries/{libraryId}/documents", consumes = "multipart/form-data")
  public Object upload(
      @AuthenticationPrincipal ApiCredentialPrincipal p,
      @PathVariable long libraryId,
      @RequestParam MultipartFile file,
      MultipartHttpServletRequest request)
      throws IOException {
    parameters(request);
    var files = request.getMultiFileMap();
    if (files.size() != 1 || !files.containsKey("file") || files.get("file").size() != 1)
      throw new ApiException(400, "请仅提供一个file文件字段");
    return new Envelope(writes.upload(p, libraryId, requestKey(request), file));
  }

  @PostMapping(
      value = "/v1/libraries/{libraryId}/documents/{documentId}/transition",
      consumes = "application/json")
  public Object transition(
      @AuthenticationPrincipal ApiCredentialPrincipal p,
      @PathVariable long libraryId,
      @PathVariable long documentId,
      @RequestBody JsonNode body,
      HttpServletRequest request) {
    parameters(request);
    if (!body.isObject()
        || body.size() != 2
        || !body.path("action").isTextual()
        || !body.path("version").isIntegralNumber()
        || !body.path("version").canConvertToLong())
      throw new ApiException(400, "请提供action和整数version两个字段");
    return new Envelope(
        writes.transition(
            p,
            libraryId,
            documentId,
            requestKey(request),
            body.path("version").longValue(),
            body.path("action").textValue()));
  }

  @PostMapping(value = "/v1/libraries/{libraryId}/conversations", consumes = "application/json")
  public Envelope createConversation(
      @AuthenticationPrincipal ApiCredentialPrincipal p,
      @PathVariable long libraryId,
      @RequestBody JsonNode body,
      HttpServletRequest request) {
    parameters(request);
    if (!body.isObject() || body.size() != 1 || !body.path("title").isTextual())
      throw new ApiException(400, "请提供唯一的文本字段title");
    return new Envelope(
        conversations.create(p, libraryId, requestKey(request), body.path("title").textValue()));
  }

  @GetMapping("/v1/libraries/{libraryId}/conversations/{conversationId}")
  public Envelope conversation(
      @AuthenticationPrincipal ApiCredentialPrincipal p,
      @PathVariable long libraryId,
      @PathVariable long conversationId,
      HttpServletRequest request) {
    parameters(request);
    return new Envelope(conversations.detail(p, libraryId, conversationId));
  }

  @PostMapping(
      value = "/v1/libraries/{libraryId}/conversations/{conversationId}/turns",
      consumes = "application/json")
  public Envelope ask(
      @AuthenticationPrincipal ApiCredentialPrincipal p,
      @PathVariable long libraryId,
      @PathVariable long conversationId,
      @RequestBody JsonNode body,
      HttpServletRequest request) {
    parameters(request);
    if (!body.isObject()
        || body.size() != 2
        || !body.path("question").isTextual()
        || !body.path("version").isIntegralNumber()
        || !body.path("version").canConvertToLong())
      throw new ApiException(400, "请提供文本question和整数version");
    return new Envelope(
        conversations.send(
            p,
            libraryId,
            conversationId,
            body.path("version").longValue(),
            requestKey(request),
            body.path("question").textValue()));
  }

  private void parameters(HttpServletRequest request, String... allowed) {
    var names = Set.of(allowed);
    for (var entry : request.getParameterMap().entrySet())
      if (!names.contains(entry.getKey()) || entry.getValue().length != 1)
        throw new ApiException(400, "包含不支持或重复的查询参数");
  }

  @GetMapping("/v1/libraries/{libraryId}/conversations/{conversationId}/generations")
  public org.springframework.http.ResponseEntity<Envelope> generations(
      @AuthenticationPrincipal ApiCredentialPrincipal principal,
      @PathVariable long libraryId,
      @PathVariable long conversationId,
      HttpServletRequest request) {
    parameters(request);
    return org.springframework.http.ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(new Envelope(conversations.generations(principal, libraryId, conversationId)));
  }

  @PostMapping(
      "/v1/libraries/{libraryId}/conversations/{conversationId}/generations/{requestKey}/cancel")
  public org.springframework.http.ResponseEntity<Envelope> cancelGeneration(
      @AuthenticationPrincipal ApiCredentialPrincipal principal,
      @PathVariable long libraryId,
      @PathVariable long conversationId,
      @PathVariable String requestKey,
      HttpServletRequest request) {
    parameters(request);
    if (request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null)
      throw new ApiException(400, "停止生成不接受请求正文");
    return org.springframework.http.ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(new Envelope(conversations.cancel(principal, libraryId, conversationId, requestKey)));
  }

  @GetMapping("/v1/libraries")
  public Object libraries(
      @AuthenticationPrincipal ApiCredentialPrincipal p, HttpServletRequest request) {
    parameters(request);
    return new Envelope(service.libraries(p));
  }

  @GetMapping("/v1/libraries/{libraryId}/documents")
  public Object documents(
      @AuthenticationPrincipal ApiCredentialPrincipal p,
      @PathVariable long libraryId,
      @RequestParam(required = false) Long before,
      @RequestParam(defaultValue = "20") int size,
      HttpServletRequest request) {
    parameters(request, "before", "size");
    return new Envelope(service.documents(p, libraryId, before, size));
  }

  @GetMapping("/v1/libraries/{libraryId}/documents/{documentId}")
  public Object document(
      @AuthenticationPrincipal ApiCredentialPrincipal p,
      @PathVariable long libraryId,
      @PathVariable long documentId,
      HttpServletRequest request) {
    parameters(request);
    return new Envelope(service.document(p, libraryId, documentId));
  }

  @GetMapping("/v1/libraries/{libraryId}/documents/{documentId}/processing")
  public Envelope processing(
      @AuthenticationPrincipal ApiCredentialPrincipal p,
      @PathVariable long libraryId,
      @PathVariable long documentId,
      HttpServletRequest request) {
    parameters(request);
    return new Envelope(service.processing(p, libraryId, documentId));
  }

  @GetMapping("/v1/search")
  public Object search(
      @AuthenticationPrincipal ApiCredentialPrincipal p,
      @RequestParam long libraryId,
      @RequestParam String q,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int size,
      @RequestParam(defaultValue = "fulltext") String mode,
      HttpServletRequest request) {
    parameters(request, "libraryId", "q", "page", "size", "mode");
    return new Envelope(service.search(p, libraryId, q, page, size, mode));
  }

  @RequestMapping("/**")
  public Object unsupported() {
    throw new ApiException(404, "API版本或接口不存在");
  }
}
