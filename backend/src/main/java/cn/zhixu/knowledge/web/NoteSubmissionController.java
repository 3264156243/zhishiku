package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.notes.NoteSubmissionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class NoteSubmissionController {
  private final NoteSubmissionService submissions;

  public NoteSubmissionController(NoteSubmissionService submissions) {
    this.submissions = submissions;
  }

  public record Submit(@PositiveOrZero long version, @Positive long libraryId) {}

  @PostMapping("/notes/{id}/submissions")
  public Object submit(Principal p, @PathVariable long id, @Valid @RequestBody Submit r) {
    return submissions.submit(p.getName(), id, r.version(), r.libraryId());
  }

  @GetMapping("/notes/{id}/submissions")
  public Object list(Principal p, @PathVariable long id) {
    return submissions.list(p.getName(), id);
  }

  @GetMapping("/documents/{id}/note-origin")
  public Object origin(Principal p, @PathVariable long id) {
    return submissions.origin(p.getName(), id);
  }
}
