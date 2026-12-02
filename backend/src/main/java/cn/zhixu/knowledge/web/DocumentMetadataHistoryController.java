package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.DocumentMetadataHistoryService;
import java.security.Principal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/documents/{id}/metadata/history")
public class DocumentMetadataHistoryController {
  private final DocumentMetadataHistoryService service;

  public DocumentMetadataHistoryController(DocumentMetadataHistoryService service) {
    this.service = service;
  }

  @GetMapping
  public Object list(
      Principal actor,
      @PathVariable long id,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    return service.list(actor.getName(), id, page, size);
  }
}
