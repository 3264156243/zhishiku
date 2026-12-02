package cn.zhixu.knowledge.conversation;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.security.WebGenerationAuthorization;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import org.springframework.stereotype.Service;

/** Web generation releases preparation locks before invoking the model. */
@Service
public class WebConversationService {
  private final ConversationService conversations;
  private final AccountService accounts;
  private final Clock clock;
  private final AuditService audit;
  private final GenerationAttemptService attempts;
  private final cn.zhixu.knowledge.search.HybridAnswerRetrieval retrieval;

  public WebConversationService(
      ConversationService conversations,
      AccountService accounts,
      Clock clock,
      AuditService audit,
      GenerationAttemptService attempts,
      cn.zhixu.knowledge.search.HybridAnswerRetrieval retrieval) {
    this.conversations = conversations;
    this.accounts = accounts;
    this.clock = clock;
    this.audit = audit;
    this.attempts = attempts;
    this.retrieval = retrieval;
  }

  public ConversationService.Detail send(
      String actor,
      long id,
      long version,
      String key,
      String question,
      Long retry,
      HttpServletRequest request) {
    var authorization = new WebGenerationAuthorization(request, actor, accounts, clock);
    boolean generated = false;
    GenerationAttemptService.Handle handle = null;
    try {
      handle = attempts.begin(actor, id, version, key, question, retry);
      GenerationDelivery.phase("PREPARING");
      var currentHandle = handle;
      var waiting =
          new java.util.concurrent.atomic.AtomicReference<ConversationService.WebRetrieval>();
      var generating =
          new java.util.concurrent.atomic.AtomicReference<ConversationService.Prepared>();
      try (var control =
          GenerationControl.bind(
              () -> {
                authorization.verify();
                attempts.check(currentHandle);
                var captured = waiting.get();
                if (captured != null) conversations.verifyRetrievalAuthorization(actor, captured);
                var prepared = generating.get();
                if (prepared != null) conversations.verifyCredentialSources(actor, prepared);
              })) {
        GenerationControl.check();
        var captured = conversations.captureWebRetrieval(actor, id, version, key, question, retry);
        authorization.verify();
        if (captured.existing() != null) return conversations.detail(actor, id);
        waiting.set(captured);
        GenerationControl.check();
        var intent = conversations.planWebQuestion(actor, captured);
        GenerationControl.check();
        var search = conversations.prepareAssistantSearch(actor, captured, intent);
        var vectors = retrieval.executeQueries(search.vectors());
        GenerationControl.check();
        var prepared = conversations.finishWebRetrieval(actor, captured, search, vectors);
        authorization.verify();
        if (prepared.existing() != null) return conversations.detail(actor, id);
        generating.set(prepared);
        attempts.running(handle);
        GenerationDelivery.phase("GENERATING");
        conversations.verifyGenerationAccount(actor, prepared);
        GenerationControl.check();
        var result = conversations.generateWeb(actor, prepared);
        generated = true;
        GenerationDelivery.phase("VALIDATING");
        authorization.verify();
        GenerationControl.check();
        var saved =
            conversations.commitWeb(
                actor,
                prepared,
                result,
                authorization::verify,
                () -> attempts.lockForCommit(currentHandle),
                () -> attempts.succeeded(actor, currentHandle));
        authorization.verify();
        return saved;
      }
    } catch (RuntimeException failure) {
      authorization.clear();
      RuntimeException reported = failure;
      try {
        authorization.verify();
      } catch (RuntimeException invalidIdentity) {
        reported = invalidIdentity;
      }
      if (generated) audit.record(actor, "WEB_GENERATION_RESULT_DISCARDED", "CONVERSATION", id);
      attempts.failed(actor, handle, reported);
      throw reported;
    }
  }
}
