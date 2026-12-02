package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.processing.ParserClient;
import cn.zhixu.knowledge.processing.TaskBatchService;
import cn.zhixu.knowledge.processing.TaskService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.PositiveOrZero;
import java.security.Principal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class TaskController {
  private final TaskService tasks;
  private final ParserClient parser;
  private final TaskBatchService batches;

  public TaskController(TaskService tasks, ParserClient parser, TaskBatchService batches) {
    this.tasks = tasks;
    this.parser = parser;
    this.batches = batches;
  }

  @PostMapping("/tasks/batch")
  public Object batch(Principal actor, @RequestBody TaskBatchService.Batch request) {
    return batches.execute(actor.getName(), request);
  }

  public record Version(@PositiveOrZero long version) {}

  @GetMapping("/tasks")
  public Object list(Principal actor) {
    return tasks.list(actor.getName());
  }

  @GetMapping("/tasks/{id}/report")
  public Object report(Principal actor, @PathVariable long id) {
    return tasks.report(actor.getName(), id);
  }

  @GetMapping("/documents/{id}/processing-task")
  public Object processingTask(Principal actor, @PathVariable long id) {
    return tasks.initialForDocument(actor.getName(), id);
  }

  @GetMapping("/processing/capabilities")
  public Object capabilities() {
    return parser.capabilities();
  }

  @PostMapping("/tasks/{id}/retry")
  public void retry(Principal actor, @PathVariable long id, @Valid @RequestBody Version request) {
    tasks.retry(actor.getName(), id, request.version());
  }

  @PostMapping("/tasks/{id}/cancel")
  public void cancel(Principal actor, @PathVariable long id, @Valid @RequestBody Version request) {
    tasks.cancel(actor.getName(), id, request.version());
  }
}
