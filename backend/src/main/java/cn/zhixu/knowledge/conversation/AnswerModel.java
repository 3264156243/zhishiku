package cn.zhixu.knowledge.conversation;

import java.util.List;

/** Replaceable model boundary. The mock never includes enterprise content in its answer text. */
public interface AnswerModel {
  /** Counts supplied by the provider, never estimates derived from character length. */
  record Usage(long inputTokens, long outputTokens, String providerRequestId) {
    public Usage {
      if (inputTokens < 0
          || outputTokens < 0
          || providerRequestId == null
          || providerRequestId.isBlank()
          || providerRequestId.length() > 200
          || providerRequestId.codePoints().anyMatch(Character::isISOControl))
        throw new IllegalArgumentException("Invalid provider usage receipt");
    }
  }

  record Result(String answer, Usage usage, List<Integer> citations, boolean generalKnowledge) {
    public Result(String answer, Usage usage, List<Integer> citations) {
      this(answer, usage, citations, false);
    }

    public Result(String answer, Usage usage) {
      this(answer, usage, null);
    }
  }

  enum Intent {
    ANSWER,
    FIND_DOCUMENT,
    SUMMARIZE_DOCUMENT,
    GENERAL_KNOWLEDGE,
    CLARIFY,
    OUT_OF_SCOPE,
    ASSISTANCE;

    boolean searchesDocuments() {
      return this == ANSWER || this == FIND_DOCUMENT || this == SUMMARIZE_DOCUMENT
          || this == GENERAL_KNOWLEDGE;
    }
  }

  /** Search text only. The application supplies identity and authorized sources. */
  record QuestionPlan(Intent intent, List<String> queries, String clarification) {
    public QuestionPlan {
      queries = List.copyOf(queries);
    }
  }

  record Planned(QuestionPlan plan, Usage usage) {}

  /** An adapter may attach an actual receipt when the provider reports usage on failure. */
  class Failure extends RuntimeException {
    private final Usage usage;

    public Failure(Usage usage) {
      super("Model invocation failed");
      this.usage = usage;
    }

    public Usage usage() {
      return usage;
    }
  }

  class TimedOut extends Failure {
    public TimedOut() {
      super(null);
    }
  }

  record Request(
      String systemPrompt,
      String businessPrompt,
      String question,
      java.util.List<ConversationService.Evidence> evidence,
      String promptSource,
      long promptRevision,
      java.math.BigDecimal temperature,
      int contextBudget,
      Long configurationRevision,
      boolean directEvidenceRequired) {
    public Request(String systemPrompt, String businessPrompt, String question, List<ConversationService.Evidence> evidence,
        String promptSource, long promptRevision, java.math.BigDecimal temperature, int contextBudget,
        Long configurationRevision) {
      this(systemPrompt, businessPrompt, question, evidence, promptSource, promptRevision,
          temperature, contextBudget, configurationRevision, false);
    }
  }

  String engine();

  String answer();

  default AnswerModel forLibrary(long libraryId) {
    return this;
  }

  record Selection(AnswerModel model, java.util.List<Long> libraries) {}

  default Selection selectScope(java.util.List<Long> libraries) {
    for (long library : libraries) {
      var selected = forLibrary(library);
      if (!selected.simulated()) return new Selection(selected, java.util.List.of(library));
    }
    return new Selection(forLibrary(0), java.util.List.of());
  }

  default boolean simulated() {
    return false;
  }

  /**
   * Hard input-plus-output upper bound enforced by the adapter, including provider tokenization.
   */
  default Long reservationTokens(Request request) {
    return null;
  }

  default Result complete(Request request) {
    return new Result(answer(request), null);
  }

  default Result complete(String requestId, Request request) {
    return complete(request);
  }

  default boolean supportsQueryRewrite() {
    return false;
  }

  default boolean sameProvider(AnswerModel other) {
    return this == other;
  }

  default Planned planQuestion(String requestId, String question, List<String> priorQuestions) {
    throw new UnsupportedOperationException();
  }

  default String answer(Request request) {
    return answer();
  }
}
