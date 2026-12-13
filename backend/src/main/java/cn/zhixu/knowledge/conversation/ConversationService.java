package cn.zhixu.knowledge.conversation;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.DocumentAccessSql;
import cn.zhixu.knowledge.content.DocumentProvenanceSql;
import cn.zhixu.knowledge.content.DocumentValiditySql;
import cn.zhixu.knowledge.content.LibraryMembershipSql;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.model.MeteredAnswerService;
import cn.zhixu.knowledge.model.ModelConfigurationService;
import cn.zhixu.knowledge.model.PromptTemplateService;
import cn.zhixu.knowledge.search.FulltextSearchService;
import cn.zhixu.knowledge.search.HybridAnswerRetrieval;
import cn.zhixu.knowledge.storage.DownloadTarget;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class ConversationService {
  private static final String SELECT_CONVERSATION =
      "SELECT c.*,EXISTS (SELECT 1 FROM api_conversation ac WHERE ac.conversation_id=c.id)"
          + " AS api_managed FROM knowledge_conversation c";

  public record Conversation(
      long id,
      long libraryId,
      String title,
      String state,
      long version,
      Instant updatedAt,
      boolean apiManaged,
      List<Long> scopeLibraries) {}

  /** Time facts captured for the selected, version-bound source; not an authority ranking. */
  public record EvidenceTime(
      Instant retrievedAt, Instant effectiveFrom, Instant expiresAt, Instant metadataUpdatedAt) {}

  public record Evidence(
      Long documentId,
      Long version,
      String title,
      String snippet,
      boolean unavailable,
      CitationLocator.Location location,
      Long libraryId,
      EvidenceTime timing) {
    public Evidence(
        Long documentId,
        Long version,
        String title,
        String snippet,
        boolean unavailable,
        CitationLocator.Location location,
        Long libraryId) {
      this(documentId, version, title, snippet, unavailable, location, libraryId, null);
    }

    public Evidence(
        Long documentId, Long version, String title, String snippet, boolean unavailable) {
      this(documentId, version, title, snippet, unavailable, null, null);
    }

    public Evidence(
        Long documentId,
        Long version,
        String title,
        String snippet,
        boolean unavailable,
        CitationLocator.Location location) {
      this(documentId, version, title, snippet, unavailable, location, null);
    }
  }

  public record Citation(ContentRepository.Document document, CitationLocator.Location location) {}

  public record EvidenceAssessment(
      String state,
      int selectedCount,
      int availableCount,
      Long matchedAtRetrieval,
      Boolean selectionLimited,
      String conflictAssessment) {}

  public record AnswerScope(
      List<Long> searchedLibraries, List<Long> modelLibraries, List<Evidence> matches) {}

  public record Turn(
      long id,
      String question,
      String answer,
      String engine,
      String strategy,
      List<Evidence> evidence,
      Instant createdAt,
      Long retryOfTurnId,
      EvidenceAssessment evidenceAssessment,
      PromptReference prompt,
      ConfigurationReference configuration,
      AnswerScope answerScope,
      ContextReference context) {}

  public record ContextReference(
      String policy, int retainedTurns, int omittedTurns, boolean available) {}

  private record ContextState(int retainedTurns, int omittedTurns, List<Evidence> dependencies) {}

  public record HistoryWindow(
      List<String> questions, int omittedTurns, List<Evidence> dependencies) {}

  public record ConfigurationReference(
      String source, Long revision, Integer topK, String searchMode, Integer contextBudget) {}

  public record PromptReference(String source, Long revision) {}

  public record Detail(Conversation conversation, List<Turn> turns) {}

  public record ModelStatus(String engine, boolean simulated) {}

  public record Prepared(Detail existing, Plan plan) {}

  public record WebRetrieval(
      String actor,
      long accountVersion,
      long conversationId,
      long version,
      String requestKey,
      String question,
      Long retryOfTurn,
      Detail existing,
      ModelConfigurationService.Snapshot configuration,
      HybridAnswerRetrieval.QueryPlan query,
      HistoryWindow history,
      String keywordQuery,
      AnswerModel.Selection rewriteProvider) {}

  public record AssistantSearch(
      AnswerModel.QuestionPlan plan,
      List<String> keywords,
      List<HybridAnswerRetrieval.QueryPlan> vectors) {}

  private record Retrieved(
      HybridAnswerRetrieval.Result result, Map<HybridAnswerRetrieval.Match, String> queries) {}

  private record Admission(
      Conversation conversation, String requestKey, String question, Detail existing) {}

  private record Plan(
      String actor,
      long accountVersion,
      Conversation conversation,
      String requestKey,
      String question,
      Long retryOfTurn,
      String credentialId,
      List<Long> scopes,
      List<Evidence> evidence,
      String encoded,
      AnswerModel selectedModel,
      long modelLibrary,
      HybridAnswerRetrieval.Result modelResult,
      PromptTemplateService.Snapshot snapshot,
      ModelConfigurationService.Snapshot configuration,
      AnswerScope answerScope,
      HistoryWindow history,
      AnswerModel.QuestionPlan assistantPlan) {}

  private record Stored(
      long id,
      String question,
      String answer,
      String engine,
      String strategy,
      String evidence,
      Instant createdAt,
      Long matchedAtRetrieval,
      Long retryOfTurnId,
      String promptSource,
      Long promptRevision,
      String configurationSource,
      Long configurationRevision,
      Integer topK,
      String searchMode,
      Integer contextBudget,
      AnswerScope answerScope,
      List<Integer> citations,
      ContextState context) {}

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final cn.zhixu.knowledge.security.SensitiveOutput masking;
  private final ContentRepository content;
  private final FulltextSearchService search;
  private final HybridAnswerRetrieval hybridRetrieval;
  private final AuditService audit;
  private final ObjectMapper mapper;
  private final AnswerModel model;
  private final Clock clock;
  private final CitationLocator citations;
  private final PromptTemplateService prompts;
  private final ModelConfigurationService configurations;
  private final MeteredAnswerService metered;
  private final cn.zhixu.knowledge.analytics.UsageMetricRecorder metrics;
  private final boolean queryRewriteEnabled;

  public ConversationService(
      JdbcTemplate jdbc,
      AccountService accounts,
      cn.zhixu.knowledge.security.SensitiveOutput masking,
      ContentRepository content,
      FulltextSearchService search,
      HybridAnswerRetrieval hybridRetrieval,
      AuditService audit,
      ObjectMapper mapper,
      AnswerModel model,
      Clock clock,
      CitationLocator citations,
      PromptTemplateService prompts,
      ModelConfigurationService configurations,
      MeteredAnswerService metered,
      cn.zhixu.knowledge.analytics.UsageMetricRecorder metrics,
      @org.springframework.beans.factory.annotation.Value(
              "${knowledge.answer.query-rewrite-enabled:false}")
          boolean queryRewriteEnabled) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.masking = masking;
    this.content = content;
    this.search = search;
    this.hybridRetrieval = hybridRetrieval;
    this.audit = audit;
    this.mapper = mapper;
    this.model = model;
    this.clock = clock;
    this.citations = citations;
    this.prompts = prompts;
    this.configurations = configurations;
    this.metered = metered;
    this.metrics = metrics;
    this.queryRewriteEnabled = queryRewriteEnabled;
  }

  private long user(String actor) {
    var a = accounts.require(actor);
    if (a.mustChangePassword()) throw ApiException.forbidden();
    return a.id();
  }

  private String text(String value, int max) {
    String s = value == null ? "" : value.strip();
    if (s.isEmpty()
        || s.codePointCount(0, s.length()) > max
        || s.codePoints().anyMatch(Character::isISOControl))
      throw new ApiException(400, "请输入1至" + max + "个字符，不含控制字符");
    return s;
  }

  private Conversation row(java.sql.ResultSet r, int n) throws java.sql.SQLException {
    return new Conversation(
        r.getLong("id"),
        r.getLong("library_id"),
        r.getString("title"),
        r.getString("state"),
        r.getLong("version"),
        r.getTimestamp("updated_at").toInstant(),
        r.getBoolean("api_managed"),
        read(r.getString("scope_json"), new TypeReference<List<Long>>() {}));
  }

  private <T> T read(String json, TypeReference<T> type) {
    if (json == null) return null;
    try {
      return mapper.readValue(json, type);
    } catch (IOException failure) {
      throw new IllegalStateException("Invalid stored conversation scope", failure);
    }
  }

  private String write(Object value) {
    try {
      return mapper.writeValueAsString(value);
    } catch (IOException failure) {
      throw new IllegalStateException("Cannot encode conversation scope", failure);
    }
  }

  private List<Long> readableScope(long user, Conversation c) {
    if (c.scopeLibraries() == null) return List.of(c.libraryId());
    var ids = content.accessibleLibraryIds(user, null);
    if (c.scopeLibraries().isEmpty()) return ids;
    return ids.stream().filter(c.scopeLibraries()::contains).toList();
  }

  private Conversation owned(String actor, long id, boolean lock) {
    long uid = user(actor);
    var found =
        jdbc.query(SELECT_CONVERSATION + " WHERE c.id=? AND c.owner_id=?", this::row, id, uid);
    if (found.isEmpty()) throw ApiException.hidden();
    // Library before conversation: serialize with ACL and lifecycle changes in the content service.
    var initial = found.getFirst();
    if (initial.scopeLibraries() == null) {
      content.lock(initial.libraryId());
      content.role(initial.libraryId(), uid);
    } else {
      for (long library : readableScope(uid, initial)) content.lock(library);
    }
    found =
        jdbc.query(
            SELECT_CONVERSATION + " WHERE c.id=? AND c.owner_id=?" + (lock ? " FOR UPDATE" : ""),
            this::row,
            id,
            uid);
    if (found.isEmpty()) throw ApiException.hidden();
    return found.getFirst();
  }

  public Conversation create(String actor, long library, String title) {
    content.lock(library);
    long uid = user(actor);
    jdbc.queryForObject("SELECT id FROM app_user WHERE id=? FOR UPDATE", Long.class, uid);
    content.role(library, uid);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_conversation WHERE owner_id=?", Long.class, uid)
        >= 100) throw new ApiException(409, "最多保留100个会话，请删除部分会话或清空会话");
    long id =
        content.insert(
            "INSERT INTO knowledge_conversation(owner_id,library_id,title) VALUES (?,?,?)",
            uid,
            library,
            text(title, 100));
    audit.record(actor, "CONVERSATION_CREATED", "CONVERSATION", id);
    user(actor);
    return jdbc.query(SELECT_CONVERSATION + " WHERE c.id=?", this::row, id).getFirst();
  }

  public Conversation createScoped(String actor, List<Long> libraries, String title) {
    long uid = user(actor);
    if (libraries == null
        || libraries.size() > 100
        || libraries.stream().anyMatch(id -> id == null || id < 1)
        || libraries.stream().distinct().count() != libraries.size())
      throw new ApiException(400, "请选择有效的知识库范围，最多 100 个");
    var ordered = libraries.stream().sorted().toList();
    if (ordered.size() == 1) return create(actor, ordered.getFirst(), title);
    for (long library : ordered) {
      content.role(library, uid);
      content.lock(library);
      content.role(library, uid);
    }
    jdbc.queryForObject("SELECT id FROM app_user WHERE id=? FOR UPDATE", Long.class, uid);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_conversation WHERE owner_id=?", Long.class, uid)
        >= 100) throw new ApiException(409, "最多保留100个会话，请删除部分会话或清空会话");
    long id =
        content.insert(
            "INSERT INTO knowledge_conversation(owner_id,title,scope_json) VALUES (?,?,?)",
            uid,
            text(title, 100),
            write(ordered));
    audit.record(actor, "CONVERSATION_CREATED", "CONVERSATION", id);
    user(actor);
    return jdbc.query(SELECT_CONVERSATION + " WHERE c.id=?", this::row, id).getFirst();
  }

  public List<Conversation> list(String actor) {
    long uid = user(actor);
    var libraries = content.accessibleLibraryIds(uid, null);
    for (long id : libraries) content.lock(id);
    var result =
        jdbc.query(
            SELECT_CONVERSATION
                + " LEFT JOIN "
                + LibraryMembershipSql.FOR_USER
                + " m ON m.library_id=c.library_id LEFT JOIN knowledge_library l ON"
                + " l.id=c.library_id WHERE c.owner_id=? AND (c.scope_json IS NOT NULL OR"
                + " (m.library_id IS NOT NULL AND l.state<>'DELETED')) ORDER BY"
                + " c.updated_at DESC,c.id DESC LIMIT 100",
            this::row,
            uid,
            uid,
            uid);
    user(actor);
    return result;
  }

  public Detail detail(String actor, long id) {
    var c = owned(actor, id, false);
    var result = view(actor, c);
    user(actor);
    return result;
  }

  public List<Evidence> noteContextDependencies(String actor, long id, long turnId) {
    var conversation = owned(actor, id, false);
    var rows =
        jdbc.query(
            "SELECT context_json FROM conversation_turn WHERE conversation_id=? AND id=?",
            (row, index) -> read(row.getString(1), new TypeReference<ContextState>() {}),
            id,
            turnId);
    if (rows.isEmpty()) throw ApiException.hidden();
    var state = rows.getFirst();
    if (state == null) return List.of();
    verifyHistory(
        actor,
        readableScope(user(actor), conversation),
        null,
        new HistoryWindow(List.of(), 0, state.dependencies()));
    return state.dependencies();
  }

  /** A delivery fence, applied before every answer frame and final completion event. */
  public Turn deliveryTurn(String actor, long conversation, String requestKey, Turn expected) {
    var detail = detail(actor, conversation);
    var ids =
        jdbc.query(
            "SELECT id FROM conversation_turn WHERE conversation_id=? AND request_key=?",
            (r, n) -> r.getLong(1),
            conversation,
            requestKey);
    if (ids.isEmpty()) throw ApiException.hidden();
    long id = ids.getFirst();
    var turn =
        detail.turns().stream()
            .filter(item -> item.id() == id)
            .findFirst()
            .orElseThrow(ApiException::hidden);
    if (!turn.context().available() || turn.evidence().stream().anyMatch(Evidence::unavailable))
      throw ApiException.hidden();
    if (expected != null && !turn.equals(expected)) throw ApiException.conflict();
    return turn;
  }

  public Conversation summary(String actor, long id) {
    return owned(actor, id, true);
  }

  public ModelStatus modelStatus(String actor, long library) {
    content.role(library, user(actor));
    var selected = model.forLibrary(library);
    return new ModelStatus(selected.engine(), selected.simulated());
  }

  public Detail detailForCredential(String actor, long id, String credentialId) {
    var result = view(actor, owned(actor, id, true), credentialId);
    user(actor);
    return result;
  }

  public record FeedbackScope(long conversationVersion, long turnId) {}

  public FeedbackScope feedbackScope(
      String actor, long id, long turnId, Long version, boolean write) {
    long uid = user(actor);
    var found =
        jdbc.query(SELECT_CONVERSATION + " WHERE c.id=? AND c.owner_id=?", this::row, id, uid);
    if (found.isEmpty()) throw ApiException.hidden();
    var sources =
        jdbc.query(
            "SELECT evidence_json FROM conversation_turn WHERE id=? AND conversation_id=?",
            (r, n) -> decode(r.getString(1)),
            turnId,
            id);
    if (sources.isEmpty()) throw ApiException.hidden();
    Set<Long> libraries = new TreeSet<>();
    if (found.getFirst().libraryId() > 0) libraries.add(found.getFirst().libraryId());
    else libraries.addAll(readableScope(uid, found.getFirst()));
    for (var evidence : sources.getFirst()) {
      if (evidence.documentId() == null) throw ApiException.hidden();
      libraries.addAll(
          jdbc.query(
              "SELECT source_library_id FROM document_provenance_library WHERE document_id=?",
              (r, n) -> r.getLong(1),
              evidence.documentId()));
      libraries.addAll(
          jdbc.query(
              "SELECT source_library_id FROM document_provenance_source WHERE document_id=?",
              (r, n) -> r.getLong(1),
              evidence.documentId()));
    }
    // Use the same order as note contribution, including transitive source libraries.
    for (long library : libraries) content.lock(library);
    var c = owned(actor, id, true);
    if (version != null && c.version() != version) throw ApiException.conflict();
    if (write && !c.state().equals("ACTIVE")) throw new ApiException(409, "归档会话的反馈只读，请先恢复会话");
    var turn =
        view(actor, c).turns().stream()
            .filter(t -> t.id() == turnId)
            .findFirst()
            .orElseThrow(ApiException::hidden);
    if (!turn.context().available()
        || turn.evidenceAssessment().availableCount() != turn.evidenceAssessment().selectedCount())
      throw ApiException.hidden();
    user(actor);
    return new FeedbackScope(c.version(), turnId);
  }

  public Detail send(String actor, long id, long version, String requestKey, String input) {
    return sendInternal(actor, id, version, requestKey, input, null, null);
  }

  public Prepared prepareForCredential(
      String actor, long id, long version, String requestKey, String input, String credentialId) {
    return prepareInternal(actor, id, version, requestKey, input, null, credentialId);
  }

  public void verifyCredentialSources(String actor, Prepared prepared) {
    verifyGenerationAccount(actor, prepared);
    var plan = prepared.plan();
    verifyHistory(actor, plan.scopes(), plan.credentialId(), plan.history());
    var valid =
        visibleEvidenceVersions(
            actor,
            plan.scopes(),
            plan.evidence().stream().map(Evidence::documentId).distinct().toList(),
            plan.credentialId());
    for (var source : plan.evidence()) {
      Long version = valid.get(source.documentId());
      if (version == null) throw ApiException.hidden();
      if (!Objects.equals(version, source.version())) throw ApiException.conflict();
    }
  }

  public Detail retry(String actor, long id, long turn, long version, String requestKey) {
    owned(actor, id, true);
    var questions =
        jdbc.query(
            "SELECT question FROM conversation_turn WHERE id=? AND conversation_id=?",
            (r, n) -> r.getString(1),
            turn,
            id);
    if (questions.isEmpty()) throw ApiException.hidden();
    return sendInternal(actor, id, version, requestKey, questions.getFirst(), turn, null);
  }

  private Detail sendInternal(
      String actor,
      long id,
      long version,
      String key,
      String input,
      Long retry,
      String credential) {
    var prepared = prepareInternal(actor, id, version, key, input, retry, credential);
    if (prepared.existing() != null) return prepared.existing();
    return persistInternal(actor, prepared, generateWeb(actor, prepared), () -> {});
  }

  /** Short transaction: validate the request and capture only query authorization, not vectors. */
  public WebRetrieval captureWebRetrieval(
      String actor, long id, long version, String key, String input, Long retry) {
    if (retry != null) {
      owned(actor, id, true);
      var questions =
          jdbc.query(
              "SELECT question FROM conversation_turn WHERE id=? AND conversation_id=?",
              (r, n) -> r.getString(1),
              retry,
              id);
      if (questions.isEmpty()) throw ApiException.hidden();
      input = questions.getFirst();
    }
    var request = admit(actor, id, version, key, input, retry, null);
    var c = request.conversation();
    if (request.existing() != null)
      return new WebRetrieval(
          actor,
          accounts.require(actor).authVersion(),
          id,
          c.version(),
          request.requestKey(),
          request.question(),
          retry,
          request.existing(),
          null,
          null,
          null,
          null,
          null);
    var configuration = configurations.snapshot(actor);
    var scopes = readableScope(user(actor), c);
    var declared = c.scopeLibraries() == null ? scopes : c.scopeLibraries();
    boolean greeting = QueryRewrite.greeting(request.question());
    var history =
        greeting
            ? new HistoryWindow(List.of(), 0, List.of())
            : historyWindow(
                actor,
                c,
                contextLibraries(c, scopes),
                null,
                retry,
                configuration.parameters().contextBudget());
    boolean naturalQuery =
        queryRewriteEnabled && configuration.parameters().searchMode().equals("fulltext");
    String keywordQuery =
        greeting
            ? ""
            : naturalQuery ? QueryRewrite.lexicalQuery(request.question()) : request.question();
    var query =
        hybridRetrieval.prepareQuery(
            actor,
            queryWithHistory(keywordQuery, history),
            scopes,
            declared,
            configuration.parameters().searchMode(),
            !greeting);
    AnswerModel.Selection rewrite = null;
    if (!greeting && naturalQuery && !scopes.isEmpty()) {
      var approved = model.selectScope(scopes);
      if (!approved.model().simulated()
          && approved.model().supportsQueryRewrite()
          && !approved.libraries().isEmpty()) rewrite = approved;
    }
    return new WebRetrieval(
        actor,
        accounts.require(actor).authVersion(),
        id,
        c.version(),
        request.requestKey(),
        request.question(),
        retry,
        null,
        configuration,
        query,
        history,
        keywordQuery,
        rewrite);
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
  public AnswerModel.QuestionPlan planWebQuestion(String actor, WebRetrieval captured) {
    var provider = captured.rewriteProvider();
    if (provider == null) return null;
    verifyRetrievalAuthorization(actor, captured);
    var plan =
        metered.planQuestion(
            actor,
            user(actor),
            provider.libraries().getFirst(),
            captured.conversationId(),
            captured.requestKey(),
            captured.question(),
            captured.history().questions(),
            captured.configuration().revision(),
            provider.model());
    return QueryRewrite.preserveDocumentSubject(captured.question(), plan);
  }

  public AssistantSearch prepareAssistantSearch(
      String actor, WebRetrieval captured, AnswerModel.QuestionPlan plan) {
    verifyRetrievalAuthorization(actor, captured);
    if (plan == null) {
      return new AssistantSearch(null, List.of(captured.keywordQuery()), List.of(captured.query()));
    }
    if (captured.rewriteProvider() == null) throw ApiException.conflict();
    if (plan.queries().isEmpty()) return new AssistantSearch(plan, List.of(), List.of());
    var original = captured.query();
    var queries = plan.queries().stream().map(query -> text(query, 256)).distinct().toList();
    var vectors =
        queries.stream()
            .map(
                query ->
                    new HybridAnswerRetrieval.QueryPlan(
                        original.actor(),
                        query,
                        original.scopes(),
                        original.declaredScopes(),
                        original.mode(),
                        original.approvedLibraries(),
                        original.profile(),
                        original.enabled()))
            .toList();
    return new AssistantSearch(plan, queries, vectors);
  }

  /** Non-locking, short-lived checkpoint while the external query vector is awaited. */
  public void verifyRetrievalAuthorization(String actor, WebRetrieval captured) {
    if (!actor.equals(captured.actor())
        || accounts.require(actor).authVersion() != captured.accountVersion())
      throw new ApiException(401, "身份已变化，请重新登录");
    long uid = user(actor);
    var rows =
        jdbc.query(
            SELECT_CONVERSATION + " WHERE c.id=? AND c.owner_id=?",
            this::row,
            captured.conversationId(),
            uid);
    if (rows.isEmpty()) throw ApiException.hidden();
    var current = rows.getFirst();
    if (current.scopeLibraries() == null) content.role(current.libraryId(), uid);
    if (current.version() != captured.version() || !current.state().equals("ACTIVE"))
      throw ApiException.conflict();
    if (!readableScope(uid, current).equals(captured.query().scopes())) throw ApiException.hidden();
    if (!configurations.snapshot(actor).equals(captured.configuration())
        || !hybridRetrieval.currentApproval(captured.query())) throw ApiException.conflict();
    if (captured.rewriteProvider() != null) {
      var approved = model.selectScope(captured.query().scopes());
      if (!approved.libraries().equals(captured.rewriteProvider().libraries())
          || !captured.rewriteProvider().model().sameProvider(approved.model()))
        throw ApiException.conflict();
    }
    verifyHistory(actor, captured.query().scopes(), null, captured.history());
  }

  public Prepared finishWebRetrieval(
      String actor, WebRetrieval captured, HybridAnswerRetrieval.QueryVector vector) {
    return finishWebRetrieval(
        actor,
        captured,
        new AssistantSearch(null, List.of(captured.keywordQuery()), List.of(captured.query())),
        List.of(vector));
  }

  public Prepared finishWebRetrieval(
      String actor,
      WebRetrieval captured,
      AssistantSearch searchPlan,
      List<HybridAnswerRetrieval.QueryVector> vectors) {
    verifyRetrievalAuthorization(actor, captured);
    return prepareInternal(
        actor,
        captured.conversationId(),
        captured.version(),
        captured.requestKey(),
        captured.question(),
        captured.retryOfTurn(),
        null,
        captured,
        searchPlan,
        vectors);
  }

  public Detail commitWeb(
      String actor, Prepared prepared, AnswerModel.Result generated, Runnable validation) {
    return persistInternal(actor, prepared, generated, validation);
  }

  public Detail commitWeb(
      String actor,
      Prepared prepared,
      AnswerModel.Result generated,
      Runnable validation,
      Runnable beforeWrite,
      Runnable completed) {
    return persistInternal(actor, prepared, generated, validation, beforeWrite, completed);
  }

  public void verifyGenerationAccount(String actor, Prepared prepared) {
    if (!prepared.plan().actor().equals(actor)
        || accounts.require(actor).authVersion() != prepared.plan().accountVersion())
      throw new ApiException(401, "身份已变化，请重新登录");
    user(actor);
  }

  private Prepared prepareInternal(
      String actor,
      long id,
      long version,
      String requestKey,
      String input,
      Long retryOfTurn,
      String credentialId) {
    return prepareInternal(
        actor, id, version, requestKey, input, retryOfTurn, credentialId, null, null, List.of());
  }

  private Admission admit(
      String actor,
      long id,
      long version,
      String requestKey,
      String input,
      Long retryOfTurn,
      String credentialId) {
    String question = text(input, 256);
    if (requestKey == null
        || !requestKey.matches(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
      throw new ApiException(400, "请求标识无效");
    requestKey = requestKey.toLowerCase(Locale.ROOT);
    var c = owned(actor, id, true);
    if (credentialId == null && c.apiManaged()) throw new ApiException(409, "请使用创建该会话的API凭据继续提问");
    var previous =
        jdbc.query(
            "SELECT question,retry_of_turn_id FROM conversation_turn WHERE conversation_id=? AND"
                + " request_key=?",
            (r, n) ->
                new AbstractMap.SimpleImmutableEntry<>(r.getString(1), r.getObject(2, Long.class)),
            id,
            requestKey);
    if (!previous.isEmpty()) {
      if (!previous.getFirst().getKey().equals(question)
          || !Objects.equals(previous.getFirst().getValue(), retryOfTurn))
        throw ApiException.conflict();
      var result = view(actor, c, credentialId);
      user(actor);
      return new Admission(c, requestKey, question, result);
    }
    if (c.version() != version) throw ApiException.conflict();
    if (!c.state().equals("ACTIVE")) throw new ApiException(409, "归档会话只读，请先恢复会话");
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM conversation_turn WHERE conversation_id=?", Long.class, id)
        >= 50) throw new ApiException(409, "每个会话最多50轮，请新建会话");
    return new Admission(c, requestKey, question, null);
  }

  private Prepared prepareInternal(
      String actor,
      long id,
      long version,
      String requestKey,
      String input,
      Long retryOfTurn,
      String credentialId,
      WebRetrieval captured,
      AssistantSearch searchPlan,
      List<HybridAnswerRetrieval.QueryVector> vectors) {
    var request = admit(actor, id, version, requestKey, input, retryOfTurn, credentialId);
    if (request.existing() != null) return new Prepared(request.existing(), null);
    var c = request.conversation();
    requestKey = request.requestKey();
    String question = request.question();
    boolean greeting = captured != null && captured.keywordQuery().isEmpty();
    var assistant = searchPlan == null ? null : searchPlan.plan();
    var intent = assistant == null ? AnswerModel.Intent.ANSWER : assistant.intent();
    boolean fileLookup = intent == AnswerModel.Intent.FIND_DOCUMENT;
    boolean summarize = intent == AnswerModel.Intent.SUMMARIZE_DOCUMENT;
    var configuration = configurations.snapshot(actor);
    var parameters = configuration.parameters();
    var scopes = readableScope(user(actor), c);
    if (captured != null) verifyRetrievalAuthorization(actor, captured);
    var history =
        greeting
            ? new HistoryWindow(List.of(), 0, List.of())
            : historyWindow(
                actor,
                c,
                contextLibraries(c, scopes),
                credentialId,
                retryOfTurn,
                parameters.contextBudget());
    if (captured != null && !history.equals(captured.history())) throw ApiException.conflict();
    AnswerModel.Selection selection;
    if (c.scopeLibraries() == null) {
      var single = model.forLibrary(c.libraryId());
      selection = new AnswerModel.Selection(single, single.simulated() ? List.of() : scopes);
    } else selection = model.selectScope(scopes);
    var selectedModel = selection.model();
    var modelLibraries = selection.libraries();
    boolean external = !selectedModel.simulated();
    if (external
        && history.dependencies().stream()
            .anyMatch(
                source -> !content.sourcesWithinLibraries(source.documentId(), modelLibraries)))
      throw ApiException.hidden();
    long modelLibrary = external ? modelLibraries.getFirst() : c.libraryId();
    var keywords = searchPlan == null ? List.of(question) : searchPlan.keywords();
    var semantic =
        semanticLists(
            actor,
            c,
            question,
            scopes,
            history,
            parameters.searchMode(),
            credentialId,
            captured,
            searchPlan,
            vectors);
    var searched =
        retrieveForTurn(
            actor, c, parameters, credentialId, scopes, keywords, semantic, captured, intent);
    var resultSet = searched.result();
    var selected =
        !external || fileLookup || modelLibraries.equals(scopes) || keywords.isEmpty() || greeting
            ? searched
            : retrieveForTurn(
                actor,
                c,
                parameters,
                credentialId,
                modelLibraries,
                keywords,
                semantic,
                captured,
                intent);
    var modelResult = selected.result();
    AnswerScope answerScope =
        c.scopeLibraries() == null && (captured == null || !external)
            ? null
            : new AnswerScope(
                scopes,
                modelLibraries,
                resultSet.items().stream()
                    .map(
                        item ->
                            new Evidence(
                                item.id(),
                                item.version(),
                                item.title(),
                                null,
                                false,
                                null,
                                item.libraryId()))
                    .toList());
    List<Evidence> evidence = new ArrayList<>();
    var sourceTimes = new HashMap<Long, EvidenceTime>();
    Instant retrievedAt = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    String prior = historyPrompt(history);
    int budget = parameters.contextBudget() - prior.codePointCount(0, prior.length());
    evidenceSelection:
    for (var item : modelResult.items()) {
      if (external && !fileLookup && !content.sourcesWithinLibraries(item.id(), modelLibraries))
        continue;
      String query = selected.queries().getOrDefault(item, question);
      var captures =
          summarize && external
              ? captureSummary(actor, item, query, 40)
              : captureEvidenceSet(actor, item, query, question, external && !fileLookup);
      for (var capture : captures) {
        if (external && !fileLookup) {
          var timing =
              sourceTimes.computeIfAbsent(
                  item.id(),
                  document -> captureEvidenceTime(actor, document, item.version(), retrievedAt));
          capture =
              new Evidence(
                  capture.documentId(),
                  capture.version(),
                  capture.title(),
                  capture.snippet(),
                  capture.unavailable(),
                  capture.location(),
                  capture.libraryId(),
                  timing);
        }
        if (evidence.contains(capture)) continue;
        evidence.add(capture);
        String candidate = encodeEvidence(evidence, external);
        if (candidate.codePointCount(0, candidate.length()) <= budget) continue;
        evidence.removeLast();
        if (evidence.isEmpty()) throw new ApiException(409, "单条引用超出上下文预算，请联系管理员调整配置");
        break evidenceSelection;
      }
      if (summarize && !evidence.isEmpty()) break;
    }
    String encoded = encodeEvidence(evidence, external);
    var snapshot = evidence.isEmpty() || fileLookup ? null : prompts.answerSnapshot();
    return new Prepared(
        null,
        new Plan(
            actor,
            accounts.require(actor).authVersion(),
            c,
            requestKey,
            question,
            retryOfTurn,
            credentialId,
            List.copyOf(scopes),
            List.copyOf(evidence),
            encoded,
            selectedModel,
            modelLibrary,
            modelResult,
            snapshot,
            configuration,
            answerScope,
            history,
            assistant));
  }

  private EvidenceTime captureEvidenceTime(
      String actor, long document, long version, Instant retrievedAt) {
    content.requireReadable(document, user(actor));
    var rows =
        jdbc.query(
            "SELECT dm.effective_from,dm.expires_at,dm.updated_at FROM knowledge_document d LEFT"
                + " JOIN document_metadata dm ON dm.document_id=d.id WHERE d.id=? AND d.version=?",
            (row, index) -> {
              var from = row.getObject("effective_from", LocalDateTime.class);
              var until = row.getObject("expires_at", LocalDateTime.class);
              var updated = row.getTimestamp("updated_at");
              return new EvidenceTime(
                  retrievedAt,
                  from == null ? null : from.toInstant(ZoneOffset.UTC),
                  until == null ? null : until.toInstant(ZoneOffset.UTC),
                  updated == null ? null : updated.toInstant());
            },
            document,
            version);
    if (rows.size() != 1) throw ApiException.conflict();
    content.requireReadable(document, user(actor));
    return rows.getFirst();
  }

  private String encodeEvidence(List<Evidence> evidence, boolean external) {
    try {
      return external
          ? GroundedAnswer.context(mapper, evidence)
          : mapper.writeValueAsString(evidence);
    } catch (IOException failure) {
      throw new IllegalStateException(failure);
    }
  }

  private List<List<HybridAnswerRetrieval.Match>> semanticLists(
      String actor,
      Conversation conversation,
      String question,
      List<Long> scopes,
      HistoryWindow history,
      String mode,
      String credentialId,
      WebRetrieval captured,
      AssistantSearch searchPlan,
      List<HybridAnswerRetrieval.QueryVector> vectors) {
    if (captured == null) {
      return List.of(
          hybridRetrieval.semanticMatches(
              actor,
              queryWithHistory(question, history),
              scopes,
              conversation.scopeLibraries() == null ? scopes : conversation.scopeLibraries(),
              mode,
              credentialId == null));
    }
    if (searchPlan.keywords().size() != searchPlan.vectors().size()
        || searchPlan.vectors().size() != vectors.size()) throw ApiException.conflict();
    var results = new ArrayList<List<HybridAnswerRetrieval.Match>>();
    for (int index = 0; index < vectors.size(); index++) {
      var request = searchPlan.vectors().get(index);
      if (!request.scopes().equals(scopes)) throw ApiException.hidden();
      results.add(hybridRetrieval.matchesForQuery(actor, request, vectors.get(index)));
    }
    return results;
  }

  private Retrieved retrieveForTurn(
      String actor,
      Conversation conversation,
      ModelConfigurationService.Parameters parameters,
      String credentialId,
      List<Long> scopes,
      List<String> queries,
      List<List<HybridAnswerRetrieval.Match>> semantic,
      WebRetrieval captured,
      AnswerModel.Intent intent) {
    if (captured != null && captured.keywordQuery().isEmpty())
      return emptyRetrieval("knowledge-greeting-v1");
    if (intent == AnswerModel.Intent.CLARIFY) return emptyRetrieval("assistant-clarify-v1");
    if (intent == AnswerModel.Intent.OUT_OF_SCOPE)
      return emptyRetrieval("assistant-out-of-scope-v1");
    if (intent == AnswerModel.Intent.ASSISTANCE) return emptyRetrieval("assistant-assistance-v1");
    if (queries.isEmpty()) throw ApiException.conflict();
    var ranked = new ArrayList<HybridAnswerRetrieval.Result>();
    var searchTerms = new ArrayList<String>(queries);
    for (int index = 0; index < queries.size(); index++) {
      var keyword =
          keywordLookup(actor, conversation, scopes, queries.get(index), parameters, credentialId);
      if (keyword.items().isEmpty() && captured != null && captured.rewriteProvider() != null) {
        for (String alternative : QueryRewrite.lexicalAlternatives(queries.get(index))) {
          keyword =
              keywordLookup(actor, conversation, scopes, alternative, parameters, credentialId);
          if (!keyword.items().isEmpty()) {
            searchTerms.set(index, alternative);
            break;
          }
        }
      }
      var scoped =
          intent == AnswerModel.Intent.FIND_DOCUMENT && !keyword.items().isEmpty()
              ? List.<HybridAnswerRetrieval.Match>of()
              : semantic.get(index).stream()
                  .filter(match -> scopes.contains(match.libraryId()))
                  .toList();
      ranked.add(
          hybridRetrieval.combine(scoped, keyword, parameters.topK(), parameters.searchMode()));
    }
    boolean multiQuery = queries.size() > 1;
    if (captured != null
        && ranked.stream().allMatch(result -> result.items().isEmpty())
        && !queries.contains(captured.keywordQuery())) {
      // One local fallback keeps a bad model plan from dropping an exact source match.
      searchTerms = new ArrayList<>(List.of(captured.keywordQuery()));
      ranked.clear();
      var keyword =
          keywordLookup(
              actor, conversation, scopes, searchTerms.getFirst(), parameters, credentialId);
      ranked.add(
          hybridRetrieval.combine(List.of(), keyword, parameters.topK(), parameters.searchMode()));
    }
    var documents = new HashSet<Long>();
    var matchedQueries = new LinkedHashMap<HybridAnswerRetrieval.Match, String>();
    // Interleave the ranks so one part of a compound question cannot claim every source slot.
    for (int position = 0; position < parameters.topK(); position++) {
      for (int index = 0; index < ranked.size(); index++) {
        var items = ranked.get(index).items();
        if (position >= items.size()) continue;
        var item = items.get(position);
        if (intent != AnswerModel.Intent.FIND_DOCUMENT || documents.add(item.id()))
          matchedQueries.putIfAbsent(item, searchTerms.get(index));
      }
    }
    var ordered = new ArrayList<>(matchedQueries.keySet());
    if (intent == AnswerModel.Intent.SUMMARIZE_DOCUMENT) {
      ordered.sort(
          java.util.Comparator.comparing(
              item ->
                  !item.title()
                      .toLowerCase(java.util.Locale.ROOT)
                      .contains(matchedQueries.get(item).toLowerCase(java.util.Locale.ROOT))));
    }
    String strategy =
        intent == AnswerModel.Intent.FIND_DOCUMENT
            ? "assistant-find-document-v1"
            : intent == AnswerModel.Intent.SUMMARIZE_DOCUMENT
                ? "assistant-summary-v1"
                : multiQuery ? "assistant-multi-query-v1" : ranked.getFirst().strategy();
    long count = ranked.size() == 1 ? ranked.getFirst().total() : matchedQueries.size();
    return new Retrieved(
        new HybridAnswerRetrieval.Result(
            ordered.stream().limit(parameters.topK()).toList(), count, strategy),
        matchedQueries);
  }

  private static Retrieved emptyRetrieval(String strategy) {
    return new Retrieved(new HybridAnswerRetrieval.Result(List.of(), 0, strategy), Map.of());
  }

  private FulltextSearchService.Result keywordLookup(
      String actor,
      Conversation conversation,
      List<Long> scopes,
      String query,
      ModelConfigurationService.Parameters parameters,
      String credentialId) {
    return conversation.scopeLibraries() != null
        ? search.searchSelected(
            actor,
            query,
            scopes,
            1,
            parameters.topK(),
            parameters.searchMode(),
            FulltextSearchService.Filters.defaults())
        : search.searchForCredential(
            actor,
            query,
            conversation.libraryId(),
            null,
            null,
            1,
            parameters.topK(),
            parameters.searchMode(),
            FulltextSearchService.Filters.defaults(),
            credentialId);
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
  public AnswerModel.Result generateWeb(String actor, Prepared prepared) {
    var p = prepared.plan();
    if (!p.actor().equals(actor)) throw ApiException.hidden();
    var c = p.conversation();
    var snapshot = p.snapshot();
    var selectedModel = p.selectedModel();
    var configuration = p.configuration();
    var parameters = configuration.parameters();
    var evidence = p.evidence();
    var requestKey = p.requestKey();
    var question = p.question();
    long id = c.id();
    long modelLibrary = p.modelLibrary();
    String encoded = p.encoded();
    boolean generalAllowed =
        p.assistantPlan() != null
            && p.assistantPlan().intent() == AnswerModel.Intent.GENERAL_KNOWLEDGE
            && !selectedModel.simulated()
            && modelLibrary != 0;
    var grounded =
        snapshot == null
            ? new AnswerModel.Result(assistantReply(p), null)
            : modelLibrary == 0
                ? new AnswerModel.Result(selectedModel.answer(), null)
                : metered.answerResult(
                    actor,
                    user(actor),
                    modelLibrary,
                    id,
                    requestKey,
                    new AnswerModel.Request(
                        snapshot.systemPrompt(),
                        historyPrompt(p.history())
                            + prompts.renderBusiness(snapshot, question, encoded),
                        question,
                        evidence,
                        snapshot.source(),
                        snapshot.revision(),
                        parameters.temperature(),
                        parameters.contextBudget(),
                        configuration.revision(),
                        generalAllowed),
                    selectedModel);
    if (!generalAllowed) return grounded;
    if (snapshot != null && (grounded.citations() == null || !grounded.citations().isEmpty())) {
      if (!GroundedAnswer.onlyReportsMissingEvidence(grounded.answer())) return grounded;
      grounded = new AnswerModel.Result("当前授权资料无法支持这个问题的答案。", grounded.usage(), List.of());
    }
    // A second model call starts fresh and receives no excerpts, business template or history.
    String fallbackKey =
        snapshot == null
            ? requestKey
            : java.util
                .UUID
                .nameUUIDFromBytes(
                    ("general-knowledge:" + requestKey)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString();
    var general =
        metered.answerResult(
            actor,
            user(actor),
            modelLibrary,
            id,
            fallbackKey,
            new AnswerModel.Request(
                "",
                "",
                question,
                List.of(),
                GroundedAnswer.GENERAL_SOURCE,
                1,
                parameters.temperature(),
                parameters.contextBudget(),
                configuration.revision()),
            selectedModel);
    return general.generalKnowledge() ? general : grounded;
  }

  private Detail persistInternal(
      String actor, Prepared prepared, AnswerModel.Result generated, Runnable validation) {
    return persistInternal(actor, prepared, generated, validation, () -> {}, () -> {});
  }

  private Detail persistInternal(
      String actor,
      Prepared prepared,
      AnswerModel.Result generated,
      Runnable validation,
      Runnable beforeWrite,
      Runnable completed) {
    var p = prepared.plan();
    if (!p.actor().equals(actor)) throw ApiException.hidden();
    var c = p.conversation();
    boolean general = generated.generalKnowledge();
    var snapshot = general ? null : p.snapshot();
    var selectedModel = p.selectedModel();
    var configuration = p.configuration();
    var parameters = configuration.parameters();
    var evidence = p.evidence();
    var requestKey = p.requestKey();
    var question = p.question();
    var retryOfTurn = p.retryOfTurn();
    var credentialId = p.credentialId();
    var answerScope = general ? null : p.answerScope();
    var modelResult = p.modelResult();
    String strategy = general ? "assistant-general-v1" : modelResult.strategy();
    long id = c.id();
    validation.run();
    verifyGenerationAccount(actor, prepared);
    var current = owned(actor, id, true);
    beforeWrite.run();
    var previous =
        jdbc.query(
            "SELECT question,retry_of_turn_id FROM conversation_turn WHERE conversation_id=? AND"
                + " request_key=?",
            (r, n) ->
                new AbstractMap.SimpleImmutableEntry<>(r.getString(1), r.getObject(2, Long.class)),
            id,
            requestKey);
    if (!previous.isEmpty()) {
      if (!previous.getFirst().getKey().equals(question)
          || !Objects.equals(previous.getFirst().getValue(), retryOfTurn))
        throw ApiException.conflict();
      return view(actor, current, credentialId);
    }
    if (current.version() != c.version() || !current.state().equals("ACTIVE"))
      throw ApiException.conflict();
    if (!readableScope(user(actor), current).containsAll(p.scopes())) throw ApiException.hidden();
    verifyHistory(actor, p.scopes(), credentialId, p.history());
    for (var item : evidence) {
      content.requireReadable(item.documentId(), user(actor));
      if (content.document(item.documentId()).version() != item.version())
        throw ApiException.conflict();
    }
    org.springframework.transaction.support.TransactionSynchronizationManager
        .registerSynchronization(
            new org.springframework.transaction.support.TransactionSynchronization() {
              @Override
              public void beforeCommit(boolean readOnly) {
                validation.run();
                verifyGenerationAccount(actor, prepared);
              }
            });
    String storedEvidence = write(general ? List.of() : evidence);
    jdbc.update(
        "INSERT INTO"
            + " conversation_turn(conversation_id,request_key,question,answer,engine,strategy,evidence_json,matched_at_retrieval,retry_of_turn_id,prompt_source,prompt_revision,prompt_fingerprint,configuration_source,configuration_revision,configuration_fingerprint,retrieval_top_k,retrieval_mode,context_budget,answer_scope_json,model_citations_json,context_json)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        id,
        requestKey,
        question,
        generated.answer(),
        selectedModel.engine(),
        strategy,
        storedEvidence,
        Set.of("assistant-multi-query-v1", "assistant-summary-v1", "assistant-general-v1")
                .contains(strategy)
            ? null
            : modelResult.total(),
        retryOfTurn,
        general
            ? GroundedAnswer.GENERAL_SOURCE
            : snapshot == null ? "NOT_CALLED" : snapshot.source(),
        general ? Long.valueOf(1) : snapshot == null ? null : snapshot.revision(),
        snapshot == null ? null : snapshot.fingerprint(),
        configuration.source(),
        configuration.revision(),
        configuration.fingerprint(),
        parameters.topK(),
        parameters.searchMode(),
        parameters.contextBudget(),
        answerScope == null ? null : write(answerScope),
        generated.citations() == null ? null : write(generated.citations()),
        write(
            general
                ? new ContextState(0, 0, List.of())
                : new ContextState(
                    p.history().questions().size(),
                    p.history().omittedTurns(),
                    p.history().dependencies())));
    jdbc.update(
        "UPDATE knowledge_conversation SET version=version+1,updated_at=CURRENT_TIMESTAMP(6) WHERE"
            + " id=?",
        id);
    audit.record(actor, "CONVERSATION_TURN_CREATED", "CONVERSATION", id);
    long savedTurn =
        jdbc.queryForObject(
            "SELECT id FROM conversation_turn WHERE conversation_id=? AND request_key=?",
            Long.class,
            id,
            requestKey);
    if (c.libraryId() > 0)
      metrics.question(user(actor), c.libraryId(), savedTurn, !evidence.isEmpty());
    if (retryOfTurn != null)
      audit.record(actor, "CONVERSATION_EVIDENCE_RETRIED", "CONVERSATION", id);
    var result =
        view(
            actor,
            jdbc.query(SELECT_CONVERSATION + " WHERE c.id=?", this::row, id).getFirst(),
            credentialId);
    user(actor);
    completed.run();
    return result;
  }

  public Conversation update(String actor, long id, long version, String title, String state) {
    var c = owned(actor, id, true);
    if (c.version() != version) throw ApiException.conflict();
    if (masking.projection(actor).mask(c.title()).equals(title)) title = c.title();
    ensureNoActiveGeneration(user(actor), id);
    if (!List.of("ACTIVE", "ARCHIVED").contains(state == null ? "" : state))
      throw new ApiException(400, "会话状态无效");
    jdbc.update(
        "UPDATE knowledge_conversation SET"
            + " title=?,state=?,version=version+1,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?",
        text(title, 100),
        state,
        id);
    audit.record(actor, "CONVERSATION_UPDATED", "CONVERSATION", id);
    user(actor);
    return jdbc.query(SELECT_CONVERSATION + " WHERE c.id=?", this::row, id).getFirst();
  }

  public void delete(String actor, Long id) {
    long uid = user(actor);
    jdbc.queryForObject("SELECT id FROM app_user WHERE id=? FOR UPDATE", Long.class, uid);
    ensureNoActiveGeneration(uid, id);
    // Owner can also erase conversations whose library is no longer accessible.
    if (id == null) jdbc.update("DELETE FROM knowledge_conversation WHERE owner_id=?", uid);
    else if (jdbc.update("DELETE FROM knowledge_conversation WHERE id=? AND owner_id=?", id, uid)
        != 1) throw ApiException.hidden();
    audit.record(actor, "CONVERSATION_REMOVED", "USER", uid);
    user(actor);
  }

  private void ensureNoActiveGeneration(long owner, Long conversation) {
    // Caller holds the conversation row (update/export), or the owner row (delete).
    // Admission takes owner then conversation, so a new attempt cannot cross this check.
    // Expired attempts cannot commit and must not keep an abandoned conversation locked forever.
    var args = new ArrayList<Object>();
    args.add(owner);
    args.add(
        java.sql.Timestamp.from(clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS)));
    if (conversation != null) args.add(conversation);
    long active =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM conversation_generation WHERE owner_id=?"
                + " AND state IN ('PREPARING','GENERATING','CANCEL_REQUESTED') AND deadline_at>?"
                + (conversation == null ? "" : " AND conversation_id=?"),
            Long.class,
            args.toArray());
    if (active > 0) throw new ApiException(409, "会话仍在生成，请先等待完成或停止生成后再管理会话");
  }

  private List<Evidence> decode(String json) {
    try {
      return mapper.readValue(json, new TypeReference<List<Evidence>>() {});
    } catch (IOException e) {
      throw new IllegalStateException("Invalid conversation evidence", e);
    }
  }

  private Evidence captureEvidence(
      String actor, HybridAnswerRetrieval.Match item, String question) {
    content.requireReadable(item.id(), user(actor));
    var document = content.document(item.id());
    if (document.version() != item.version()) throw ApiException.conflict();
    var capture =
        item.segment() == null
            ? citations.capture(document, question)
            : citations.indexedCapture(document, item.segment(), item.start(), item.end());
    if (item.segment() != null && capture == null) throw ApiException.conflict();
    content.requireReadable(item.id(), user(actor));
    return capture == null
        ? new Evidence(
            item.id(), item.version(), item.title(), item.snippet(), false, null, item.libraryId())
        : new Evidence(
            item.id(),
            item.version(),
            item.title(),
            capture.quote(),
            false,
            capture.location(),
            item.libraryId());
  }

  private List<Evidence> captureEvidenceSet(
      String actor,
      HybridAnswerRetrieval.Match item,
      String query,
      String question,
      boolean expand) {
    var first = captureEvidence(actor, item, query);
    if (!expand) return List.of(first);
    if (first.location() == null
        && item.title()
            .toLowerCase(java.util.Locale.ROOT)
            .contains(query.toLowerCase(java.util.Locale.ROOT)))
      return captureSummary(actor, item, query, 8);
    if (first.location() == null || first.location().segmentIndex() == null) return List.of(first);
    var document = content.document(item.id());
    if (document.version() != item.version()) throw ApiException.conflict();
    var anchor = new CitationLocator.Capture(first.snippet(), first.location());
    String selectors = query + " " + question;
    var alternatives = citations.worksheetAlternatives(document, anchor, selectors);
    var context = citations.worksheetContext(document, anchor, selectors);
    if (!context.isEmpty() || !alternatives.isEmpty()) {
      var expanded = new ArrayList<Evidence>();
      expanded.add(first);
      // Alternative records remain independently located evidence, never merged into the hit row.
      for (var alternative : alternatives) {
        expanded.add(
            new Evidence(
                item.id(),
                item.version(),
                item.title(),
                alternative.quote(),
                false,
                alternative.location(),
                item.libraryId()));
        for (var capture : citations.worksheetContext(document, alternative, selectors))
          expanded.add(
              new Evidence(
                  item.id(),
                  item.version(),
                  item.title(),
                  capture.quote(),
                  false,
                  capture.location(),
                  item.libraryId()));
      }
      for (var capture : context)
        expanded.add(
            new Evidence(
                item.id(),
                item.version(),
                item.title(),
                capture.quote(),
                false,
                capture.location(),
                item.libraryId()));
      content.requireReadable(item.id(), user(actor));
      if (content.metadata(item.id()).version() != item.version()) throw ApiException.conflict();
      return List.copyOf(expanded);
    }
    var next =
        citations.followingOcrValue(
            document, new CitationLocator.Capture(first.snippet(), first.location()));
    if (next == null) return List.of(first);
    content.requireReadable(item.id(), user(actor));
    return List.of(
        first,
        new Evidence(
            item.id(),
            item.version(),
            item.title(),
            next.quote(),
            false,
            next.location(),
            item.libraryId()));
  }

  private List<Evidence> captureSummary(
      String actor, HybridAnswerRetrieval.Match item, String query, int limit) {
    content.requireReadable(item.id(), user(actor));
    var document = content.document(item.id());
    if (document.version() != item.version()) throw ApiException.conflict();
    var captures = citations.partition(document, limit);
    content.requireReadable(item.id(), user(actor));
    if (captures.isEmpty()) return List.of(captureEvidence(actor, item, query));
    return captures.stream()
        .map(
            capture ->
                new Evidence(
                    item.id(),
                    item.version(),
                    item.title(),
                    capture.quote(),
                    false,
                    capture.location(),
                    item.libraryId()))
        .toList();
  }

  private Evidence selectedEvidence(String actor, Conversation conversation, long turn, int index) {
    if (index < 0) throw new ApiException(400, "引用序号无效");
    var found =
        view(actor, conversation).turns().stream()
            .filter(value -> value.id() == turn)
            .findFirst()
            .orElseThrow(ApiException::hidden);
    if (index >= found.evidence().size()) throw ApiException.hidden();
    var evidence = found.evidence().get(index);
    if (evidence.unavailable()) throw ApiException.hidden();
    return evidence;
  }

  public Citation citation(String actor, long id, long turn, int index) {
    var conversation = owned(actor, id, false);
    var evidence = selectedEvidence(actor, conversation, turn, index);
    content.requireReadable(evidence.documentId(), user(actor));
    var document = content.document(evidence.documentId());
    if (document.version() != evidence.version()) throw ApiException.hidden();
    if (evidence.location() != null
        && !citations.matches(document, evidence.location(), evidence.snippet()))
      throw new ApiException(409, "引用位置与资料不一致，请重新检索");
    selectedEvidence(actor, conversation, turn, index);
    content.requireReadable(evidence.documentId(), user(actor));
    return new Citation(document, evidence.location());
  }

  private String noEvidenceAnswer(String strategy) {
    if ("knowledge-greeting-v1".equals(strategy)) return "你好！我是知识助手，可以帮你查阅公司制度、办事流程或资料。你想了解什么？";
    return "没有找到能回答这个问题的资料。可以补充具体事项或资料名称，我再帮你查。";
  }

  private String assistantReply(Plan plan) {
    var intent = plan.assistantPlan();
    if (intent == null) return noEvidenceAnswer(plan.modelResult().strategy());
    return switch (intent.intent()) {
      case CLARIFY -> intent.clarification();
      case OUT_OF_SCOPE -> "我可以帮你查资料、解释术语和回答知识问题。你想了解什么？";
      case ASSISTANCE -> "我可以帮你找原件、解释公司制度、概括文件，也可以回答通用知识问题。直接说你想了解什么就行。";
      case FIND_DOCUMENT ->
          plan.evidence().isEmpty()
              ? "没找到对应文件。你可以补充文件名称、部门或大致用途，我再帮你找。"
              : "找到 " + plan.evidence().size() + " 份相关资料。可以在下方打开原文。";
      case ANSWER, SUMMARIZE_DOCUMENT, GENERAL_KNOWLEDGE ->
          noEvidenceAnswer(plan.modelResult().strategy());
    };
  }

  private List<Long> contextLibraries(Conversation conversation, List<Long> scopes) {
    if (conversation.scopeLibraries() == null) {
      return model.forLibrary(conversation.libraryId()).simulated()
          ? scopes
          : List.of(conversation.libraryId());
    }
    var selection = model.selectScope(scopes);
    return selection.model().simulated() ? scopes : selection.libraries();
  }

  private List<Evidence> contextSources(Stored turn) {
    return java.util.stream.Stream.concat(
            decode(turn.evidence()).stream(),
            turn.context() == null
                ? java.util.stream.Stream.empty()
                : turn.context().dependencies().stream())
        .toList();
  }

  private HistoryWindow historyWindow(
      String actor,
      Conversation conversation,
      List<Long> scopes,
      String credentialId,
      Long beforeTurn,
      int budget) {
    var stored =
        jdbc
            .query(
                "SELECT * FROM conversation_turn WHERE conversation_id=? ORDER BY id DESC LIMIT 50",
                this::storedTurn,
                conversation.id())
            .stream()
            .filter(turn -> beforeTurn == null || turn.id() < beforeTurn)
            .toList();
    var ids =
        stored.stream()
            .flatMap(turn -> contextSources(turn).stream())
            .map(Evidence::documentId)
            .filter(Objects::nonNull)
            .distinct()
            .toList();
    var valid = visibleEvidenceVersions(actor, scopes, ids, credentialId);
    var withinScope = new HashMap<Long, Boolean>();
    var questions = new ArrayList<String>();
    var sources = new LinkedHashMap<Long, Evidence>();
    int characters = 0;
    int limit = Math.min(2048, budget / 4);
    for (var turn : stored) {
      var dependencies = contextSources(turn);
      boolean pendingQuestion =
          turn == stored.getFirst()
              && "NOT_CALLED".equals(turn.promptSource())
              && (turn.strategy().startsWith("authorized-")
                  || Set.of(
                          "assistant-clarify-v1",
                          "assistant-multi-query-v1",
                          "assistant-find-document-v1",
                          "assistant-summary-v1")
                      .contains(turn.strategy()))
              && turn.answerScope() != null
              && !scopes.isEmpty()
              && turn.answerScope().modelLibraries().equals(scopes);
      if (questions.size() >= 6
          || (dependencies.isEmpty() && !pendingQuestion)
          || dependencies.stream()
              .anyMatch(
                  source ->
                      source.documentId() == null
                          || !Objects.equals(valid.get(source.documentId()), source.version())
                          || !withinScope.computeIfAbsent(
                              source.documentId(),
                              document -> content.sourcesWithinLibraries(document, scopes))))
        continue;
      String encoded = write(turn.question());
      int size = encoded.codePointCount(0, encoded.length()) + 2;
      var next = new LinkedHashMap<>(sources);
      for (var source : dependencies)
        next.put(
            source.documentId(),
            new Evidence(source.documentId(), source.version(), null, null, false));
      if (characters + size + 160 > limit || next.size() > 40) continue;
      questions.add(turn.question());
      characters += size;
      sources = next;
    }
    Collections.reverse(questions);
    return new HistoryWindow(
        List.copyOf(questions), stored.size() - questions.size(), List.copyOf(sources.values()));
  }

  private String queryWithHistory(String question, HistoryWindow history) {
    if (history.questions().isEmpty()) return question;
    return "对话前问（仅用于理解主题）\n" + String.join("\n", history.questions()) + "\n当前问题\n" + question;
  }

  private String historyPrompt(HistoryWindow history) {
    if (history.questions().isEmpty()) return "";
    return "对话前问，仅供理解指代与主题，不能作为事实来源。较早内容可能已省略。\n"
        + write(history.questions())
        + "\n本轮问题与重新授权的资料如下。\n";
  }

  private void verifyHistory(
      String actor, List<Long> scopes, String credentialId, HistoryWindow history) {
    var valid =
        visibleEvidenceVersions(
            actor,
            scopes,
            history.dependencies().stream().map(Evidence::documentId).toList(),
            credentialId);
    for (var source : history.dependencies()) {
      Long version = valid.get(source.documentId());
      if (version == null) throw ApiException.hidden();
      if (!Objects.equals(version, source.version())) throw ApiException.conflict();
    }
  }

  private String evidenceLabel(String state) {
    return switch (state) {
      case "NO_EVIDENCE" -> "未找到证据";
      case "UNAVAILABLE" -> "历史引用全部不可用";
      case "PARTIALLY_UNAVAILABLE" -> "部分历史引用不可用";
      default -> "检索到可用摘录";
    };
  }

  private Turn visibleTurn(Stored t, Map<Long, Long> valid, List<Long> libraries) {
    boolean contextAvailable =
        t.context() == null
            || t.context().dependencies().stream()
                .allMatch(
                    source -> Objects.equals(valid.get(source.documentId()), source.version()));
    var evidence =
        decode(t.evidence()).stream()
            .map(
                e ->
                    contextAvailable
                            && e.documentId() != null
                            && Objects.equals(valid.get(e.documentId()), e.version())
                        ? e
                        : new Evidence(null, null, null, null, true))
            .toList();
    int available = (int) evidence.stream().filter(e -> !e.unavailable()).count();
    String state =
        evidence.isEmpty()
            ? "NO_EVIDENCE"
            : available == 0
                ? "UNAVAILABLE"
                : available < evidence.size() ? "PARTIALLY_UNAVAILABLE" : "RETRIEVED";
    boolean invalid = !contextAvailable || available < evidence.size();
    Long matched = invalid ? null : t.matchedAtRetrieval();
    Boolean limited = matched == null ? null : matched > evidence.size();
    String answer =
        invalid
            ? "原回答引用的资料当前存在不可用项，回答内容已隐藏。请重新检索后核对当前资料。"
            : evidence.isEmpty()
                    && (t.promptSource() == null || t.promptSource().equals("NOT_CALLED"))
                    && !t.strategy().startsWith("assistant-")
                ? noEvidenceAnswer(t.strategy())
                : t.answer();
    var old = t.answerScope();
    var scope =
        old == null
            ? null
            : new AnswerScope(
                old.searchedLibraries().stream().filter(libraries::contains).toList(),
                old.modelLibraries().stream().filter(libraries::contains).toList(),
                old.matches().stream()
                    .filter(e -> Objects.equals(valid.get(e.documentId()), e.version()))
                    .toList());
    var cited =
        t.citations() == null
            ? evidence
            : t.citations().stream().map(index -> evidence.get(index - 1)).toList();
    return new Turn(
        t.id(),
        t.question(),
        answer,
        t.engine(),
        t.strategy(),
        cited,
        t.createdAt(),
        t.retryOfTurnId(),
        new EvidenceAssessment(
            state, evidence.size(), available, matched, limited, "NOT_EVALUATED"),
        new PromptReference(
            t.promptSource() == null ? "NOT_RECORDED" : t.promptSource(), t.promptRevision()),
        new ConfigurationReference(
            t.configurationSource() == null ? "NOT_RECORDED" : t.configurationSource(),
            t.configurationRevision(),
            t.topK(),
            t.searchMode(),
            t.contextBudget()),
        scope,
        t.context() == null
            ? new ContextReference("NOT_RECORDED", 0, 0, true)
            : new ContextReference(
                "RECENT_QUESTIONS_V1",
                t.context().retainedTurns(),
                t.context().omittedTurns(),
                contextAvailable));
  }

  private Detail view(String actor, Conversation c) {
    return view(actor, c, null);
  }

  private Detail view(String actor, Conversation c, String credentialId) {
    var stored =
        jdbc.query(
            "SELECT * FROM conversation_turn WHERE conversation_id=? ORDER BY id LIMIT 50",
            this::storedTurn,
            c.id());
    return new Detail(c, visibleTurns(actor, readableScope(user(actor), c), stored, credentialId));
  }

  private Stored storedTurn(java.sql.ResultSet r, int index) throws java.sql.SQLException {
    return new Stored(
        r.getLong("id"),
        r.getString("question"),
        r.getString("answer"),
        r.getString("engine"),
        r.getString("strategy"),
        r.getString("evidence_json"),
        r.getTimestamp("created_at").toInstant(),
        r.getObject("matched_at_retrieval", Long.class),
        r.getObject("retry_of_turn_id", Long.class),
        r.getString("prompt_source"),
        r.getObject("prompt_revision", Long.class),
        r.getString("configuration_source"),
        r.getObject("configuration_revision", Long.class),
        r.getObject("retrieval_top_k", Integer.class),
        r.getString("retrieval_mode"),
        r.getObject("context_budget", Integer.class),
        read(r.getString("answer_scope_json"), new TypeReference<AnswerScope>() {}),
        read(r.getString("model_citations_json"), new TypeReference<List<Integer>>() {}),
        read(r.getString("context_json"), new TypeReference<ContextState>() {}));
  }

  public record EvaluationCandidate(long id, String title, String engine, Instant createdAt) {}

  private static final String PERSONAL_WEB_TURN =
      " FROM knowledge_conversation c JOIN conversation_turn t ON t.conversation_id=c.id"
          + " WHERE c.owner_id=? AND c.library_id=? AND NOT EXISTS"
          + " (SELECT 1 FROM api_conversation a WHERE a.conversation_id=c.id)";

  public List<EvaluationCandidate> evaluationCandidates(
      String actor, long library, String question) {
    long uid = user(actor);
    content.lock(library);
    content.role(library, uid);
    var result =
        jdbc
            .query(
                "SELECT t.id,c.title,t.engine,t.created_at,t.question"
                    + PERSONAL_WEB_TURN
                    + " AND t.question=? ORDER BY t.id DESC LIMIT 50",
                (r, n) ->
                    question.equals(r.getString(5))
                        ? new EvaluationCandidate(
                            r.getLong(1),
                            r.getString(2),
                            r.getString(3),
                            r.getTimestamp(4).toInstant())
                        : null,
                uid,
                library,
                question)
            .stream()
            .filter(Objects::nonNull)
            .limit(20)
            .toList();
    user(actor);
    return result;
  }

  public List<Turn> evaluationAnswers(String actor, long library, List<Long> ids, boolean lock) {
    if (ids.isEmpty()) return List.of();
    if (ids.size() > 100) throw new IllegalArgumentException("Too many evaluation turns");
    long uid = user(actor);
    content.lock(library);
    content.role(library, uid);
    List<Object> parameters = new ArrayList<>(List.of(uid, library));
    parameters.addAll(ids);
    var stored =
        jdbc.query(
            "SELECT t.*"
                + PERSONAL_WEB_TURN
                + " AND t.id IN ("
                + String.join(",", Collections.nCopies(ids.size(), "?"))
                + ")"
                + (lock ? " FOR UPDATE" : ""),
            this::storedTurn,
            parameters.toArray());
    var visible = visibleTurns(actor, List.of(library), stored, null);
    user(actor);
    return visible;
  }

  private List<Turn> visibleTurns(
      String actor, List<Long> libraries, List<Stored> stored, String credentialId) {
    var ids =
        stored.stream()
            .flatMap(
                turn ->
                    java.util.stream.Stream.concat(
                        contextSources(turn).stream(),
                        turn.answerScope() == null
                            ? java.util.stream.Stream.empty()
                            : turn.answerScope().matches().stream()))
            .map(Evidence::documentId)
            .filter(Objects::nonNull)
            .distinct()
            .toList();
    var valid = visibleEvidenceVersions(actor, libraries, ids, credentialId);
    return stored.stream().map(t -> visibleTurn(t, valid, libraries)).toList();
  }

  private Map<Long, Long> visibleEvidenceVersions(
      String actor, List<Long> libraries, List<Long> ids, String credentialId) {
    Map<Long, Long> valid = new HashMap<>();
    if (!ids.isEmpty() && !libraries.isEmpty()) {
      List<Object> args = new ArrayList<>();
      args.addAll(libraries);
      long uid = user(actor);
      args.add(uid);
      args.add(uid);
      args.addAll(libraries);
      args.addAll(ids);
      LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
      for (int i = 0; i < 4; i++) args.add(now);
      String sql =
          DocumentValiditySql.forLibraries(libraries.size())
              + "SELECT d.id,d.version FROM knowledge_document d JOIN knowledge_library l ON"
              + " l.id=d.library_id JOIN "
              + LibraryMembershipSql.FOR_USER
              + " m ON m.library_id=l.id LEFT"
              + " JOIN document_metadata dm ON dm.document_id=d.id WHERE d.library_id IN ("
              + String.join(",", Collections.nCopies(libraries.size(), "?"))
              + ") AND d.id IN"
              + " ("
              + String.join(",", Collections.nCopies(ids.size(), "?"))
              + ") AND l.state<>'DELETED' AND d.status='PUBLISHED' AND d.parse_state='READY' AND"
              + " d.deleted_at IS NULL AND "
              + DocumentAccessSql.allowed("d", "m.user_id")
              + " AND "
              + DocumentValiditySql.active("d", "dm", "?");
      if (credentialId != null) {
        sql += " AND " + DocumentProvenanceSql.withinCredential("d");
        args.add(credentialId);
      }
      jdbc.query(
          sql,
          (org.springframework.jdbc.core.RowCallbackHandler)
              r -> valid.put(r.getLong(1), r.getLong(2)),
          args.toArray());
    }
    return valid;
  }

  private String md(String value) {
    return value.replace("\\", "\\\\").replaceAll("([`*_{}\\[\\]()#+.!<>|~-])", "\\\\$1");
  }

  @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = IOException.class)
  public void export(String actor, long id, long version, DownloadTarget target)
      throws IOException {
    export(actor, id, version, target, "");
  }

  @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = IOException.class)
  public void export(
      String actor, long id, long version, DownloadTarget target, String sourceOrigin)
      throws IOException {
    var c = owned(actor, id, true);
    if (c.version() != version) throw ApiException.conflict();
    ensureNoActiveGeneration(user(actor), id);
    var d = view(actor, c);
    var projection = masking.projection(actor);
    var body = new StringBuilder("# ").append(md(projection.mask(c.title()))).append("\n\n");
    for (var t : d.turns()) {
      body.append("## 问题\n\n")
          .append(md(projection.mask(t.question())))
          .append("\n\n时间：")
          .append(t.createdAt())
          .append("\n\n")
          .append(md(projection.mask(t.answer())))
          .append("\n\n模型：")
          .append(t.prompt().source().equals("NOT_CALLED") ? "未调用" : md(t.engine()))
          .append("\n\n策略：")
          .append(t.strategy())
          .append("\n\n");
      var assessment = t.evidenceAssessment();
      body.append("提示词版本记录：").append(t.prompt().source());
      if (t.prompt().revision() != null) body.append(" V").append(t.prompt().revision());
      body.append("\n\n");
      body.append("证据状态：")
          .append(evidenceLabel(assessment.state()))
          .append("；当前可用摘录：")
          .append(assessment.availableCount())
          .append("/")
          .append(assessment.selectedCount())
          .append("。\n\n");
      if (assessment.matchedAtRetrieval() != null)
        body.append("检索当时授权命中：").append(assessment.matchedAtRetrieval()).append("份资料。\n\n");
      body.append("检索配置：").append(t.configuration().source());
      if (t.context().retainedTurns() > 0 || t.context().omittedTurns() > 0)
        body.append("；上下文保留")
            .append(t.context().retainedTurns())
            .append("轮问题，省略")
            .append(t.context().omittedTurns())
            .append("轮，历史问题不作为证据");
      if (t.configuration().revision() != null)
        body.append(" V").append(t.configuration().revision());
      if (t.configuration().topK() != null)
        body.append("；最多检索").append(t.configuration().topK()).append("份资料摘录");
      body.append("；未进行证据充分性和语义冲突判断。\n\n");
      if (t.retryOfTurnId() != null)
        body.append("重新检索自问答轮次：").append(t.retryOfTurnId()).append("\n\n");
      for (int index = 0; index < t.evidence().size(); index++) {
        var e = t.evidence().get(index);
        if (e.unavailable()) body.append("来源当前不可用，摘录已隐藏。\n\n");
        else {
          body.append("来源：")
              .append(md(projection.mask(e.title())))
              .append("；资料ID：")
              .append(e.documentId())
              .append("；版本：")
              .append(e.version())
              .append("\n\n");
          if (!sourceOrigin.isEmpty()) {
            body.append("[核对原文](<")
                .append(sourceOrigin)
                .append("/#citation=")
                .append(id)
                .append('/')
                .append(t.id())
                .append('/')
                .append(index)
                .append(">)\n\n");
          }
          body.append(md(projection.mask(e.snippet()))).append("\n\n");
          if (e.location() != null) {
            body.append("原文位置：")
                .append(md(projection.mask(e.location().label())))
                .append("；内容版本：V")
                .append(e.location().contentRevision())
                .append("\n\n");
          } else body.append("该引用未采集正文定位，请在原文中核对。\n\n");
        }
      }
    }
    user(actor);
    byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
    projection.record("CHAT_EXPORT");
    var out = target.begin("会话-" + id + ".md", bytes.length);
    out.write(bytes);
    out.flush();
    audit.record(actor, "CONVERSATION_EXPORTED", "CONVERSATION", id + ":" + version);
    user(actor);
  }
}
