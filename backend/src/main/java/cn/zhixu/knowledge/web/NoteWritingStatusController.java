package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.notes.NoteWritingStatusService;
import java.security.Principal;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class NoteWritingStatusController {
  private final NoteWritingStatusService writing;

  public NoteWritingStatusController(NoteWritingStatusService writing) {
    this.writing = writing;
  }

  @GetMapping("/api/admin/writing-model/status")
  public ResponseEntity<NoteWritingStatusService.Status> status(Principal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(writing.status(principal.getName()));
  }
}
