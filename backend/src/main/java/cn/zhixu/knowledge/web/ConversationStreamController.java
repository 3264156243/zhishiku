package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.conversation.*;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.security.WebGenerationAuthorization;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.*;
import jakarta.validation.Valid;
import java.io.IOException;
import java.security.Principal;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/conversations")
public class ConversationStreamController {
  private final WebConversationService web;
  private final ConversationService conversations;
  private final AccountService accounts;
  private final Clock clock;
  private final ObjectMapper mapper;
  private final cn.zhixu.knowledge.security.SensitiveOutput masking;
  // Bounded synchronous servlet streams; no request-context transfer to worker threads.
  private final Semaphore capacity = new Semaphore(4);
  private final Set<String> actors = ConcurrentHashMap.newKeySet();

  public ConversationStreamController(
      WebConversationService web,
      ConversationService conversations,
      AccountService accounts,
      cn.zhixu.knowledge.security.SensitiveOutput masking,
      Clock clock,
      ObjectMapper mapper) {
    this.web = web;
    this.conversations = conversations;
    this.accounts = accounts;
    this.masking = masking;
    this.clock = clock;
    this.mapper = mapper;
  }

  @PostMapping(value = "/{id}/turns/stream", produces = "text/event-stream")
  public void send(
      Principal actor,
      @PathVariable long id,
      @Valid @RequestBody ConversationController.Send body,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    deliver(
        actor.getName(),
        id,
        body.version(),
        body.requestId(),
        body.question(),
        null,
        request,
        response);
  }

  @PostMapping(value = "/{id}/turns/{turn}/retry/stream", produces = "text/event-stream")
  public void retry(
      Principal actor,
      @PathVariable long id,
      @PathVariable long turn,
      @Valid @RequestBody ConversationController.Retry body,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    deliver(actor.getName(), id, body.version(), body.requestId(), null, turn, request, response);
  }

  private void deliver(
      String actor,
      long id,
      long version,
      String key,
      String question,
      Long retry,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    key = GenerationAttemptService.key(key);
    var guard = new WebGenerationAuthorization(request, actor, accounts, clock);
    conversations.detail(actor, id); // Reject hidden resources before committing stream headers.
    if (!capacity.tryAcquire()) throw new ApiException(429, "当前生成连接较多，请稍后重试");
    if (!actors.add(actor)) {
      capacity.release();
      throw new ApiException(429, "已有问答连接在处理，请稍后重试");
    }
    var sink = new Sink(response, guard);
    try (var delivery = GenerationDelivery.bind(sink::progress)) {
      response.setContentType("text/event-stream;charset=UTF-8");
      response.setHeader("Cache-Control", "no-store");
      response.setHeader("X-Accel-Buffering", "no");
      sink.progress("PREPARING");
      web.send(actor, id, version, key, question, retry, request);
      var expected = conversations.deliveryTurn(actor, id, key, null);
      // Structured answer and citations have been validated and saved before any text frame.
      // Apply rules before splitting frames so a number cannot straddle the boundary.
      var projection = masking.projection(actor);
      String answer = projection.mask(expected.answer());
      projection.record("CHAT_STREAM");
      if (answer.length() > 24000) throw new ApiException(500, "回答长度超出输出限制");
      for (int start = 0; start < answer.length(); ) {
        int end =
            answer.offsetByCodePoints(
                start, Math.min(256, answer.codePointCount(start, answer.length())));
        conversations.deliveryTurn(actor, id, key, expected);
        sink.event("answer", Map.of("text", answer.substring(start, end), "turnId", expected.id()));
        start = end;
      }
      conversations.deliveryTurn(actor, id, key, expected);
      sink.event("done", Map.of("conversationId", id, "turnId", expected.id(), "requestId", key));
    } catch (RuntimeException failure) {
      if (!sink.disconnected) {
        int status = failure instanceof ApiException api ? api.status : 500;
        try {
          sink.error(
              status,
              status == 401
                  ? "身份已失效，请重新登录"
                  : status == 409
                      ? "生成已停止或内容状态已变化，请刷新记录"
                      : status == 404
                          ? "会话或来源当前不可用"
                          : status == 504 ? "生成已超时，请重新提问" : "生成未完成，请查看记录后重试");
        } catch (GenerationControl.Stopped disconnected) {
          /* Connection already closed. */
        }
      }
    } finally {
      guard.clear();
      actors.remove(actor);
      capacity.release();
    }
  }

  private final class Sink {
    private final HttpServletResponse response;
    private final WebGenerationAuthorization guard;
    private long lastProgress;
    private String lastPhase;
    private boolean disconnected;

    Sink(HttpServletResponse response, WebGenerationAuthorization guard) {
      this.response = response;
      this.guard = guard;
    }

    void progress(String phase) {
      long now = System.nanoTime();
      if (phase.equals(lastPhase) && now - lastProgress < TimeUnit.SECONDS.toNanos(1)) return;
      event("progress", Map.of("phase", phase));
      lastPhase = phase;
      lastProgress = now;
    }

    void event(String kind, Object data) {
      guard.verify();
      write(kind, data);
    }

    void error(int status, String message) {
      write("error", Map.of("status", status, "message", message));
    }

    void write(String kind, Object data) {
      try {
        var output = response.getOutputStream();
        output.write(
            ("event: " + kind + "\ndata: " + mapper.writeValueAsString(data) + "\n\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        output.flush();
        response.flushBuffer();
      } catch (IOException closed) {
        disconnected = true;
        throw new GenerationControl.Disconnected();
      }
    }
  }
}
