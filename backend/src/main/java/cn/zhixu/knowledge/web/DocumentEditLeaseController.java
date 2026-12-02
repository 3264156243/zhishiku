package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.DocumentEditLeaseService;
import com.fasterxml.jackson.databind.JsonNode;
import java.security.Principal;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/documents/{document}/edit-lease")
public class DocumentEditLeaseController {
  private final DocumentEditLeaseService leases;

  public DocumentEditLeaseController(DocumentEditLeaseService leases) {
    this.leases = leases;
  }

  private DocumentEditLeaseService.Proof proof(JsonNode input) {
    if (!input.isObject()
        || input.size() != 2
        || !input.path("token").isTextual()
        || !input.path("fence").isIntegralNumber()
        || !input.path("fence").canConvertToLong()) throw new ApiException(400, "请提供编辑凭证与整数围栏两个字段");
    return DocumentEditLeaseService.proof(
        input.path("token").textValue(), input.path("fence").asText());
  }

  @GetMapping
  public Object get(Principal p, @PathVariable long document) {
    return leases.get(p.getName(), document);
  }

  @PostMapping
  public Object acquire(Principal p, @PathVariable long document) {
    return leases.acquire(p.getName(), document);
  }

  @PostMapping("/renew")
  public Object renew(Principal p, @PathVariable long document, @RequestBody JsonNode input) {
    return leases.renew(p.getName(), document, proof(input));
  }

  @PostMapping("/release")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void release(Principal p, @PathVariable long document, @RequestBody JsonNode input) {
    leases.release(p.getName(), document, proof(input));
  }
}
