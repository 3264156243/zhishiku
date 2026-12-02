package cn.zhixu.knowledge.model;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.conversation.AnswerModel;
import cn.zhixu.knowledge.conversation.GenerationControl;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

@Service
public class MeteredAnswerService {
  private final AnswerModel model;
  private final ModelCallLedger ledger;

  public MeteredAnswerService(AnswerModel model, ModelCallLedger ledger) {
    this.model = model;
    this.ledger = ledger;
  }

  public String answer(
      String actor,
      long userId,
      long libraryId,
      long conversationId,
      String requestKey,
      AnswerModel.Request request) {
    return answer(
        actor, userId, libraryId, conversationId, requestKey, request, model.forLibrary(libraryId));
  }

  public String answer(
      String actor,
      long userId,
      long libraryId,
      long conversationId,
      String requestKey,
      AnswerModel.Request request,
      AnswerModel selected) {
    return answerResult(actor, userId, libraryId, conversationId, requestKey, request, selected)
        .answer();
  }

  public AnswerModel.Result answerResult(
      String actor,
      long userId,
      long libraryId,
      long conversationId,
      String requestKey,
      AnswerModel.Request request,
      AnswerModel selected) {
    GenerationControl.check();
    String id =
        ledger.begin(
            actor,
            userId,
            libraryId,
            conversationId,
            requestKey,
            selected.engine(),
            selected.simulated(),
            request.promptRevision(),
            request.configurationRevision(),
            selected.simulated() ? null : selected.reservationTokens(request));
    return invoke(actor, id, () -> {
      var result = selected.complete(id, request);
      if (result != null && (result.answer() == null || result.answer().isBlank()))
        throw new AnswerModel.Failure(result.usage());
      return result;
    }, AnswerModel.Result::usage);
  }

  public AnswerModel.QuestionPlan planQuestion(
      String actor, long userId, long libraryId, long conversationId, String requestKey,
      String question, List<String> priorQuestions, Long configurationRevision,
      AnswerModel selected) {
    GenerationControl.check();
    // The adapter has no hard token bound for planning, so skip the optional call under a monthly quota.
    if (ledger.getQuota(userId).monthlyTokens() != null) return null;
    String rewriteKey = UUID.nameUUIDFromBytes(
        ("query-rewrite:" + requestKey).getBytes(StandardCharsets.UTF_8))
        .toString();
    String id;
    try {
      id = ledger.begin(actor, userId, libraryId, conversationId, rewriteKey, selected.engine(),
          false, null, configurationRevision, null, "QUERY_REWRITE");
    } catch (GenerationControl.Stopped stopped) {
      throw stopped;
    } catch (ApiException unavailable) {
      if (unavailable.status == 409 || unavailable.status == 429) return null;
      throw unavailable;
    }
    try {
      return invoke(actor, id, () -> {
        var result = selected.planQuestion(id, question, priorQuestions);
        if (result != null && result.plan() == null) throw new AnswerModel.Failure(result.usage());
        return result;
      }, AnswerModel.Planned::usage).plan();
    } catch (GenerationControl.Stopped stopped) {
      throw stopped;
    } catch (ApiException unavailable) {
      if (unavailable.status == 502 || unavailable.status == 504) return null;
      throw unavailable;
    }
  }

  private <T> T invoke(
      String actor, String id, Supplier<T> call, Function<T, AnswerModel.Usage> usageOf) {
    T result;
    try {
      GenerationControl.check();
      result = call.get();
      if (result == null) throw new AnswerModel.Failure(null);
    } catch (RuntimeException failure) {
      var usage = failure instanceof AnswerModel.Failure reported ? reported.usage() : null;
      ledger.finish(actor, id, "FAILED", usage);
      if (failure instanceof GenerationControl.Stopped) throw failure;
      if (failure instanceof AnswerModel.TimedOut) throw new ApiException(504, "模型调用超时，请以新尝试重试");
      throw new ApiException(502, "模型调用失败，已记录本次调用状态，请稍后以新请求重试");
    }
    // A settlement storage failure leaves a pending ledger entry and blocks duplicate invocation.
    ledger.finish(actor, id, "SUCCEEDED", usageOf.apply(result));
    return result;
  }
}
