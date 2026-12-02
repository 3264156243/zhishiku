package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.notes.NoteService;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/notes")
public class NoteExportController {
  private final NoteService notes;

  public NoteExportController(NoteService notes) {
    this.notes = notes;
  }

  @GetMapping("/search")
  public Object search(
      Principal p,
      @RequestParam(defaultValue = "") String q,
      @RequestParam(required = false) Long folderId,
      @RequestParam(required = false) Long tagId) {
    return notes.search(p.getName(), q, folderId, tagId);
  }

  @GetMapping("/{id}/export")
  public void export(
      Principal p, @PathVariable long id, @RequestParam long version, HttpServletResponse response)
      throws IOException {
    notes.exportMarkdown(p.getName(), id, version, DownloadResponse.target(response));
  }
}
