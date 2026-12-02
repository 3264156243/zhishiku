package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.notes.NoteService;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/notes")
public class NoteExportController {
  private final NoteService notes;
  private final DownloadAdmission downloads;

  public NoteExportController(NoteService notes, DownloadAdmission downloads) {
    this.notes = notes;
    this.downloads = downloads;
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
      Principal p,
      @PathVariable long id,
      @RequestParam long version,
      @RequestParam(required = false) Long attachmentVersion,
      @RequestParam(defaultValue = "md") String format,
      HttpServletResponse response)
      throws IOException {
    if (!format.equals("md") && !format.equals("zip"))
      throw new ApiException(400, "导出格式仅支持 md 或 zip");
    downloads.download(
        p.getName(),
        response,
        () ->
            notes.export(
                p.getName(),
                id,
                version,
                attachmentVersion,
                format.equals("zip"),
                DownloadResponse.target(response)));
  }
}
