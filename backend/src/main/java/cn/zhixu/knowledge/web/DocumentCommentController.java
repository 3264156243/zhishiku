package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.content.DocumentCommentService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class DocumentCommentController {
  private final DocumentCommentService comments;

  public DocumentCommentController(DocumentCommentService comments) {
    this.comments = comments;
  }

  public record Create(
      @NotBlank @Size(max = 2000) String body,
      @Size(max = 5) List<@NotNull @Pattern(regexp = "[A-Za-z0-9_.-]{3,64}") String> mentions) {}

  @GetMapping("/documents/{document}/comments")
  public DocumentCommentService.Page<DocumentCommentService.Comment> list(
      Principal actor, @PathVariable long document, @RequestParam(required = false) Long before) {
    return comments.list(actor.getName(), document, before == null ? Long.MAX_VALUE : before);
  }

  @GetMapping("/documents/{document}/comments/{id}")
  public DocumentCommentService.Comment read(
      Principal actor, @PathVariable long document, @PathVariable long id) {
    return comments.read(actor.getName(), document, id);
  }

  @PostMapping("/documents/{document}/comments")
  @ResponseStatus(HttpStatus.CREATED)
  public Map<String, Long> create(
      Principal actor, @PathVariable long document, @Valid @RequestBody Create request) {
    return Map.of(
        "id",
        comments.create(
            actor.getName(),
            document,
            request.body(),
            request.mentions() == null ? List.of() : request.mentions()));
  }

  @GetMapping("/comment-mentions")
  public DocumentCommentService.Page<DocumentCommentService.Notice> inbox(
      Principal actor, @RequestParam(required = false) Long before) {
    return comments.inbox(actor.getName(), before == null ? Long.MAX_VALUE : before);
  }

  @GetMapping("/comment-mentions/{notice}/target")
  public DocumentCommentService.Target openNotice(Principal actor, @PathVariable long notice) {
    return comments.openNotice(actor.getName(), notice);
  }
}
