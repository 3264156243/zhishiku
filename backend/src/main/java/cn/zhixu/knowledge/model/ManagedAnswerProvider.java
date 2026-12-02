package cn.zhixu.knowledge.model;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.conversation.AnswerModel;
import cn.zhixu.knowledge.conversation.MockAnswerModel;
import cn.zhixu.knowledge.conversation.OpenAiCompatibleAnswerModel;
import cn.zhixu.knowledge.identity.AccountService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ManagedAnswerProvider {
  public record State(
      long version,
      boolean available,
      List<String> endpoints,
      String baseUrl,
      String model,
      Long libraryId,
      List<Long> libraryIds,
      boolean keyConfigured,
      boolean tested,
      boolean enabled) {}

  private record Config(
      long version,
      String baseUrl,
      String model,
      Long library,
      String secret,
      boolean enabled,
      boolean tested,
      String scopeJson) {
    byte[] binding() {
      return (baseUrl + "\n" + model + "\n" + library + (scopeJson == null ? "" : "\n" + scopeJson))
          .getBytes(StandardCharsets.UTF_8);
    }
  }

  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final AuditService audit;
  private final MockAnswerModel mock;
  private final ObjectMapper mapper;
  private final List<String> allowed;
  private final boolean management;
  private final SecretKeySpec master;
  private final SecureRandom random = new SecureRandom();
  private final TransactionTemplate transactions;

  public ManagedAnswerProvider(
      JdbcTemplate jdbc,
      AccountService accounts,
      AuditService audit,
      MockAnswerModel mock,
      ObjectMapper mapper,
      PlatformTransactionManager transactionManager,
      @Value("${knowledge.answer.management-enabled:false}") boolean management,
      @Value("${knowledge.answer.approved-endpoints:}") String endpoints,
      @Value("${knowledge.answer.encryption-key:}") String key) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.audit = audit;
    this.mock = mock;
    this.mapper = mapper;
    this.management = management;
    this.allowed =
        Arrays.stream(endpoints.split(","))
            .map(String::strip)
            .filter(s -> !s.isEmpty())
            .map(s -> s.replaceFirst("/+$", ""))
            .distinct()
            .toList();
    this.master = loadKey(key);
    this.transactions = new TransactionTemplate(transactionManager);
    this.transactions.setIsolationLevel(
        org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  private static SecretKeySpec loadKey(String key) {
    if (key.isBlank()) return null;
    try {
      byte[] value = Base64.getDecoder().decode(key.strip());
      if (value.length == 32) return new SecretKeySpec(value, "AES");
    } catch (IllegalArgumentException ignored) {
      // Return a configuration error without including credential material.
    }
    throw new IllegalArgumentException("Managed answer encryption requires a 32-byte Base64 key");
  }

  private void admin(String actor) {
    accounts.requireAdmin(actor);
    if (accounts.require(actor).mustChangePassword()) throw ApiException.forbidden();
  }

  private boolean available() {
    return management && master != null && !allowed.isEmpty();
  }

  private void ready() {
    if (!available()) throw new ApiException(503, "模型后台配置尚未启用，请检查服务端加密配置");
  }

  private Config config(boolean lock) {
    return jdbc.queryForObject(
        """
        SELECT version_no,base_url,engine,library_id,encrypted_key,enabled,tested,library_ids_json
        FROM managed_answer_provider WHERE id=1
        """
            + (lock ? " FOR UPDATE" : ""),
        (r, n) ->
            new Config(
                r.getLong(1),
                r.getString(2),
                r.getString(3),
                r.getObject(4, Long.class),
                r.getString(5),
                r.getBoolean(6),
                r.getBoolean(7),
                r.getString(8)));
  }

  private List<Long> libraries(Config config) {
    if (config.scopeJson() == null)
      return config.library() == null ? List.of() : List.of(config.library());
    try {
      return mapper.readValue(
          config.scopeJson(), new com.fasterxml.jackson.core.type.TypeReference<List<Long>>() {});
    } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
      throw new ApiException(503, "模型授权范围无法读取");
    }
  }

  private State state(Config c) {
    return new State(
        c.version(),
        available(),
        allowed,
        c.baseUrl(),
        c.model(),
        c.library(),
        libraries(c),
        c.secret() != null,
        c.tested(),
        c.enabled());
  }

  public State get(String actor) {
    admin(actor);
    return state(config(false));
  }

  private void version(Config c, long version) {
    if (c.version() != version) throw ApiException.conflict();
  }

  private void target(Config c) {
    endpoint(c);
    var selected = libraries(c);
    if (selected.isEmpty() || selected.stream().anyMatch(id -> !active(id)))
      throw new ApiException(409, "请选择处于活动状态的知识库");
  }

  private void endpoint(Config c) {
    if (c.baseUrl() == null || !allowed.contains(c.baseUrl()))
      throw new ApiException(400, "请选择部署时批准的模型接口");
  }

  private boolean active(long library) {
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_library WHERE id=? AND state='ACTIVE'",
            Long.class,
            library)
        == 1;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public State save(
      String actor, long version, String baseUrl, String model, long library, String key) {
    return saveScope(actor, version, baseUrl, model, List.of(library), key);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public State saveScope(
      String actor, long version, String baseUrl, String model, List<Long> selected, String key) {
    admin(actor);
    ready();
    var current = config(true);
    version(current, version);
    if (current.enabled()) throw new ApiException(409, "停用后才能修改模型连接");
    if (selected == null
        || selected.isEmpty()
        || selected.size() > 100
        || selected.stream().anyMatch(id -> id == null || id < 1)
        || selected.stream().distinct().count() != selected.size())
      throw new ApiException(400, "请选择有效的模型授权知识库");
    var ordered = selected.stream().sorted().toList();
    String encoded =
        ordered.size() == 1
            ? null
            : "["
                + ordered.stream()
                    .map(String::valueOf)
                    .collect(java.util.stream.Collectors.joining(","))
                + "]";
    long library = ordered.getFirst();
    var updated = new Config(version, baseUrl, model, library, null, false, false, encoded);
    target(updated);
    if (key == null || key.isBlank()) {
      if (!baseUrl.equals(current.baseUrl()) || current.secret() == null)
        throw new ApiException(400, "首次配置或更换接口时请填写密钥");
      key = decrypt(current);
    }
    adapter(updated, key);
    jdbc.update(
        """
        UPDATE managed_answer_provider SET base_url=?,engine=?,library_id=?,encrypted_key=?,library_ids_json=?,
          tested=FALSE,version_no=version_no+1 WHERE id=1
        """,
        baseUrl,
        model,
        library,
        encrypt(updated, key),
        encoded);
    audit.record(actor, "ANSWER_PROVIDER_SAVED", "ANSWER_PROVIDER", 1);
    return state(config(false));
  }

  public State test(String actor, long version) {
    var tested =
        transactions.execute(
            status -> {
              admin(actor);
              ready();
              var current = config(true);
              version(current, version);
              if (current.enabled()) throw new ApiException(409, "停用后才能测试保存的配置");
              target(current);
              if (current.secret() == null) throw new ApiException(409, "请先保存密钥");
              if (jdbc.update(
                      """
                      UPDATE managed_answer_provider SET last_test_at=CURRENT_TIMESTAMP(6),tested=FALSE,
                        version_no=version_no+1 WHERE id=1
                        AND (last_test_at IS NULL OR last_test_at<?)
                      """,
                      java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(30)))
                  != 1) throw new ApiException(429, "请在 30 秒后重试连接测试");
              audit.record(actor, "ANSWER_PROVIDER_TEST_STARTED", "ANSWER_PROVIDER", 1);
              return config(false);
            });
    try {
      adapter(tested, decrypt(tested)).testConnection();
    } catch (AnswerModel.Failure failure) {
      audit.record(actor, "ANSWER_PROVIDER_TEST_FAILED", "ANSWER_PROVIDER", 1);
      throw new ApiException(502, "模型连接测试失败，请检查服务端连通性及密钥");
    }
    return transactions.execute(
        status -> {
          admin(actor);
          var current = config(true);
          version(current, tested.version());
          target(current);
          jdbc.update(
              "UPDATE managed_answer_provider SET tested=TRUE,version_no=version_no+1 WHERE id=1");
          audit.record(actor, "ANSWER_PROVIDER_TEST_SUCCEEDED", "ANSWER_PROVIDER", 1);
          return state(config(false));
        });
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public State enable(String actor, long version, boolean enabled) {
    admin(actor);
    if (enabled) ready();
    var current = config(true);
    version(current, version);
    if (current.enabled() == enabled) return state(current);
    if (enabled) {
      target(current);
      if (!current.tested()) throw new ApiException(409, "请先完成连接测试");
      adapter(current, decrypt(current));
    }
    jdbc.update(
        "UPDATE managed_answer_provider SET enabled=?,version_no=version_no+1 WHERE id=1", enabled);
    audit.record(
        actor,
        enabled ? "ANSWER_PROVIDER_ENABLED" : "ANSWER_PROVIDER_DISABLED",
        "ANSWER_PROVIDER",
        1);
    return state(config(false));
  }

  public AnswerModel select(long library) {
    return selectForScope(List.of(library)).model();
  }

  public AnswerModel.Selection selectForScope(List<Long> readable) {
    var current = config(false);
    if (!current.enabled()) return new AnswerModel.Selection(mock, List.of());
    var allowedLibraries =
        libraries(current).stream().filter(readable::contains).filter(this::active).toList();
    if (allowedLibraries.isEmpty()) return new AnswerModel.Selection(mock, List.of());
    ready();
    endpoint(current);
    return new AnswerModel.Selection(adapter(current, decrypt(current)), allowedLibraries);
  }

  private OpenAiCompatibleAnswerModel adapter(Config settings, String key) {
    try {
      return new OpenAiCompatibleAnswerModel(
          mock, mapper, settings.baseUrl(), settings.model(), key, settings.library(), 512, 25);
    } catch (IllegalArgumentException invalid) {
      throw new ApiException(400, "模型地址、标识或密钥格式无效");
    }
  }

  private String encrypt(Config c, String key) {
    try {
      byte[] nonce = new byte[12];
      random.nextBytes(nonce);
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, master, new GCMParameterSpec(128, nonce));
      cipher.updateAAD(c.binding());
      byte[] sealed = cipher.doFinal(key.getBytes(StandardCharsets.UTF_8));
      return Base64.getEncoder()
          .encodeToString(
              ByteBuffer.allocate(nonce.length + sealed.length).put(nonce).put(sealed).array());
    } catch (GeneralSecurityException failure) {
      throw new ApiException(503, "模型密钥保存失败");
    }
  }

  private String decrypt(Config c) {
    if (master == null || c.secret() == null) throw new ApiException(503, "模型密钥不可用");
    try {
      byte[] stored = Base64.getDecoder().decode(c.secret());
      if (stored.length < 29) throw new IllegalArgumentException();
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, master, new GCMParameterSpec(128, stored, 0, 12));
      cipher.updateAAD(c.binding());
      return new String(cipher.doFinal(stored, 12, stored.length - 12), StandardCharsets.UTF_8);
    } catch (GeneralSecurityException | IllegalArgumentException failure) {
      throw new ApiException(503, "模型密钥无法解密，请在停用后重新配置");
    }
  }
}
