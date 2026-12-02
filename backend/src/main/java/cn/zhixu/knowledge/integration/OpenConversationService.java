package cn.zhixu.knowledge.integration;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.conversation.GenerationAttemptService;
import cn.zhixu.knowledge.conversation.GenerationControl;
import cn.zhixu.knowledge.identity.AccountService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class OpenConversationService {
  public static final String SCOPE = "KNOWLEDGE_ASK";

  private record Creation(Long conversationId, long libraryId, String titleHash) {}

  private record Question(
      ConversationService.Prepared prepared, GenerationAttemptService.Handle attempt) {}

  private final ApiCredentialService credentials;
  private final ContentRepository content;
  private final AccountService accounts;
  private final ConversationService conversations;
  private final JdbcTemplate jdbc;
  private final GenerationAttemptService attempts;
  private final TransactionTemplate transaction;

  public OpenConversationService(
      ApiCredentialService credentials,
      ContentRepository content,
      AccountService accounts,
      ConversationService conversations,
      JdbcTemplate jdbc,
      GenerationAttemptService attempts,
      PlatformTransactionManager transactions) {
    this.credentials = credentials;
    this.content = content;
    this.accounts = accounts;
    this.conversations = conversations;
    this.jdbc = jdbc;
    this.attempts = attempts;
    this.transaction = new TransactionTemplate(transactions);
    this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  private void authorize(ApiCredentialPrincipal principal, long library, boolean withSources) {
    if (library < 1) throw new ApiException(400, "知识库标识需为正整数");
    credentials.authorize(principal, SCOPE, library);
    if (withSources) {
      // Keep source ACL and lifecycle updates from racing retrieval and publication.
      for (long id : credentials.allowedLibraries(principal).stream().sorted().toList())
        content.lock(id);
    } else {
      content.lock(library);
    }
    content.role(library, accounts.require(principal.getName()).id());
  }

  private String creationKey(String value) {
    if (value == null || value.length() != 36)
      throw new ApiException(400, "Idempotency-Key需为标准UUID");
    try {
      String normalized = UUID.fromString(value).toString();
      if (normalized.equalsIgnoreCase(value)) return normalized;
    } catch (IllegalArgumentException ignored) {
      // Use the same error for all malformed keys.
    }
    throw new ApiException(400, "Idempotency-Key需为标准UUID");
  }

  private String titleHash(String title) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(title.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  public ConversationService.Conversation create(
      ApiCredentialPrincipal principal, long library, String key, String title) {
    authorize(principal, library, false);
    key = creationKey(key);
    String normalizedTitle = title == null ? "" : title.strip();
    if (normalizedTitle.isEmpty()
        || normalizedTitle.codePointCount(0, normalizedTitle.length()) > 100
        || normalizedTitle.codePoints().anyMatch(Character::isISOControl))
      throw new ApiException(400, "请输入1至100个字符的会话标题，不含控制字符");
    String hash = titleHash(normalizedTitle);
    var previous =
        jdbc.query(
            "SELECT conversation_id,library_id,title_hash FROM api_conversation"
                + " WHERE credential_id=? AND request_key=?",
            (r, n) -> new Creation(r.getObject(1, Long.class), r.getLong(2), r.getString(3)),
            principal.credentialId(),
            key);
    if (!previous.isEmpty()) {
      var saved = previous.getFirst();
      if (saved.libraryId() != library || !saved.titleHash().equals(hash))
        throw new ApiException(409, "相同请求标识已用于不同的会话创建内容");
      if (saved.conversationId() == null) throw ApiException.hidden();
      var result = conversations.summary(principal.getName(), saved.conversationId());
      credentials.used(principal, "CONVERSATION_CREATE_REPLAYED");
      return result;
    }
    var created = conversations.create(principal.getName(), library, normalizedTitle);
    jdbc.update(
        "INSERT INTO"
            + " api_conversation(credential_id,request_key,conversation_id,library_id,title_hash)"
            + " VALUES (?,?,?,?,?)",
        principal.credentialId(),
        key,
        created.id(),
        library,
        hash);
    credentials.used(principal, "CONVERSATION_CREATED");
    return conversations.summary(principal.getName(), created.id());
  }

  private void requireBinding(ApiCredentialPrincipal principal, long library, long id) {
    if (id < 1) throw new ApiException(400, "会话标识需为正整数");
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM api_conversation WHERE credential_id=? AND library_id=?"
                + " AND conversation_id=?",
            Long.class,
            principal.credentialId(),
            library,
            id)
        != 1) throw ApiException.hidden();
  }

  public ConversationService.Detail detail(
      ApiCredentialPrincipal principal, long library, long id) {
    authorize(principal, library, true);
    requireBinding(principal, library, id);
    var result =
        conversations.detailForCredential(principal.getName(), id, principal.credentialId());
    credentials.used(principal, "CONVERSATION_READ");
    return result;
  }

  public java.util.List<GenerationAttemptService.View> generations(
      ApiCredentialPrincipal principal, long library, long id) {
    authorize(principal, library, false);
    requireBinding(principal, library, id);
    var result = attempts.history(principal.getName(), id);
    credentials.used(principal, "CONVERSATION_GENERATIONS_READ");
    return result;
  }

  public GenerationAttemptService.View cancel(
      ApiCredentialPrincipal principal, long library, long id, String requestKey) {
    authorize(principal, library, false);
    requireBinding(principal, library, id);
    var result = attempts.cancel(principal.getName(), id, requestKey);
    credentials.used(principal, "CONVERSATION_GENERATION_STOPPED");
    return result;
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public ConversationService.Detail send(
      ApiCredentialPrincipal principal,
      long library,
      long id,
      long version,
      String requestKey,
      String question) {
    if (version < 0) throw new ApiException(400, "会话版本需为非负整数");
    String actor = principal.getName();
    var request = prepare(principal, library, id, version, requestKey, question);
    if (request.prepared().existing() != null) return request.prepared().existing();
    var attempt = request.attempt();
    Runnable check =
        () -> {
          credentials.checkCurrent(principal, SCOPE, library);
          requireBinding(principal, library, id);
          content.role(library, accounts.require(actor).id());
          attempts.check(attempt);
        };
    try (var control = GenerationControl.bind(check)) {
      GenerationControl.check();
      conversations.verifyCredentialSources(actor, request.prepared());
      var generated = conversations.generateWeb(actor, request.prepared());
      GenerationControl.check();
      return transaction.execute(
          status -> {
            authorize(principal, library, true);
            requireBinding(principal, library, id);
            // Serialize account invalidation with publication, before taking the conversation lock.
            jdbc.queryForObject(
                "SELECT id FROM app_user WHERE id=? FOR UPDATE",
                Long.class,
                accounts.require(actor).id());
            Runnable validate =
                () -> {
                  credentials.checkCurrent(principal, SCOPE, library);
                  conversations.verifyCredentialSources(actor, request.prepared());
                };
            return conversations.commitWeb(
                actor,
                request.prepared(),
                generated,
                validate,
                () -> attempts.lockForCommit(attempt),
                () -> {
                  attempts.succeeded(actor, attempt);
                  credentials.used(principal, "CONVERSATION_ASKED");
                });
          });
    } catch (RuntimeException failure) {
      if (!(failure instanceof ApiException api
          && api.status == 429
          && attempts.releaseBeforeModelCall(attempt))) attempts.failed(actor, attempt, failure);
      throw failure;
    }
  }

  private Question prepare(
      ApiCredentialPrincipal principal,
      long library,
      long id,
      long version,
      String requestKey,
      String question) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (true) {
      try {
        return transaction.execute(
            status -> {
              authorize(principal, library, true);
              requireBinding(principal, library, id);
              var attempt =
                  attempts.begin(principal.getName(), id, version, requestKey, question, null);
              var prepared =
                  conversations.prepareForCredential(
                      principal.getName(),
                      id,
                      version,
                      requestKey,
                      question,
                      principal.credentialId());
              if (prepared.existing() != null) credentials.used(principal, "CONVERSATION_ASKED");
              else attempts.running(attempt);
              return new Question(prepared, attempt);
            });
      } catch (GenerationAttemptService.InProgress pending) {
        if (System.nanoTime() >= deadline) throw pending;
        try {
          Thread.sleep(50);
        } catch (InterruptedException stopped) {
          Thread.currentThread().interrupt();
          throw pending;
        }
      }
    }
  }
}
