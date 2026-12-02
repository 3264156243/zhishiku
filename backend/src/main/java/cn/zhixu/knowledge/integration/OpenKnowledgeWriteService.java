package cn.zhixu.knowledge.integration;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.DocumentProvenanceSql;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.processing.DocumentImportService;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
public class OpenKnowledgeWriteService {
  public record Result(
      long documentId,
      long libraryId,
      String status,
      String parseState,
      long version,
      boolean replayed) {}

  private record Request(String hash, Result result) {}

  private final ApiCredentialService credentials;
  private final ContentRepository repository;
  private final ContentService content;
  private final DocumentImportService imports;
  private final AccountService accounts;
  private final JdbcTemplate jdbc;

  public OpenKnowledgeWriteService(
      ApiCredentialService credentials,
      ContentRepository repository,
      ContentService content,
      DocumentImportService imports,
      AccountService accounts,
      JdbcTemplate jdbc) {
    this.credentials = credentials;
    this.repository = repository;
    this.content = content;
    this.imports = imports;
    this.accounts = accounts;
    this.jdbc = jdbc;
  }

  private long authorize(ApiCredentialPrincipal principal, long library, String scope) {
    if (library < 1) throw new ApiException(400, "知识库标识需为正整数");
    // The credential row lock also serializes identical request keys across libraries.
    credentials.authorize(principal, scope, library);
    repository.lock(library);
    long user = accounts.require(principal.getName()).id();
    repository.role(library, user);
    // Review capability is checked after resource visibility: revoked reviewers must not
    // learn that another author's unpublished document still exists through a 403 response.
    if (!scope.equals("DOCUMENT_REVIEW") && !repository.has(library, user, "EDIT"))
      throw ApiException.forbidden();
    repository.requireWritable(library);
    return user;
  }

  private void readable(ApiCredentialPrincipal principal, long library, long document, long user) {
    repository.requireReadable(document, user);
    if (repository.metadata(document).libraryId() != library) throw ApiException.hidden();
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_document d WHERE d.id=? AND "
                + DocumentProvenanceSql.withinCredential("d"),
            Long.class,
            document,
            principal.credentialId())
        != 1) throw ApiException.hidden();
  }

  private MessageDigest digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private String hash(String... fields) {
    var digest = digest();
    for (String field : fields) {
      byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
      digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
      digest.update(bytes);
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private String key(String key) {
    if (key == null || !key.matches("[A-Za-z0-9._:-]{8,128}"))
      throw new ApiException(400, "Idempotency-Key需为8至128位字母、数字或._:-");
    // Hashing preserves case-sensitive keys on both MySQL and H2 collations.
    return hash(key);
  }

  private Result replay(
      ApiCredentialPrincipal principal, String key, String hash, long library, long user) {
    var previous =
        jdbc.query(
            "SELECT * FROM api_write_request WHERE credential_id=? AND key_hash=?",
            (r, i) ->
                new Request(
                    r.getString("request_hash"),
                    new Result(
                        r.getLong("document_id"),
                        r.getLong("library_id"),
                        r.getString("result_status"),
                        r.getString("result_parse_state"),
                        r.getLong("result_version"),
                        true)),
            principal.credentialId(),
            key);
    if (previous.isEmpty()) return null;
    var value = previous.getFirst();
    if (!value.hash().equals(hash)) throw new ApiException(409, "相同请求标识已用于不同的操作或内容");
    readable(principal, library, value.result().documentId(), user);
    credentials.used(principal, "WRITE_REPLAYED");
    return value.result();
  }

  private Result save(ApiCredentialPrincipal principal, String key, String hash, long id) {
    var document = repository.metadata(id);
    Result result =
        new Result(
            id,
            document.libraryId(),
            document.status(),
            document.parseState(),
            document.version(),
            false);
    jdbc.update(
        "INSERT INTO api_write_request(credential_id,key_hash,request_hash,library_id,document_id,"
            + "result_status,result_parse_state,result_version) VALUES (?,?,?,?,?,?,?,?)",
        principal.credentialId(),
        key,
        hash,
        result.libraryId(),
        id,
        result.status(),
        result.parseState(),
        result.version());
    credentials.used(principal, "DOCUMENT_WRITTEN");
    return result;
  }

  public Result upload(
      ApiCredentialPrincipal principal, long library, String requestKey, MultipartFile file)
      throws IOException {
    long user = authorize(principal, library, "DOCUMENT_UPLOAD");
    String key = key(requestKey);
    String filename = file.getOriginalFilename();
    if (filename == null
        || filename.length() > 255
        || filename.contains("/")
        || filename.contains("\\")
        || filename.codePoints().anyMatch(Character::isISOControl))
      throw new ApiException(400, "文件名不合法");
    if (file.getSize() <= 0 || file.getSize() > 100L * 1024 * 1024)
      throw new ApiException(400, "单文件须非空且不超过100MiB");
    var digest = digest();
    long size = 0;
    try (var input = file.getInputStream()) {
      byte[] buffer = new byte[65536];
      int count;
      while ((count = input.read(buffer)) != -1) {
        size += count;
        if (size > 100L * 1024 * 1024) throw new ApiException(400, "单文件不能超过100MiB");
        digest.update(buffer, 0, count);
      }
    }
    if (size != file.getSize()) throw new ApiException(400, "文件实际长度与声明不符");
    String fileHash = HexFormat.of().formatHex(digest.digest());
    String hash = hash("UPLOAD", Long.toString(library), filename, fileHash);
    Result replay = replay(principal, key, hash, library, user);
    if (replay != null) return replay;
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_document WHERE library_id=? AND sha256=?",
            Long.class,
            library,
            fileHash)
        > 0) throw new ApiException(409, "同库已存在相同内容的资料，请核对已有文档");
    String lower = filename.toLowerCase(Locale.ROOT);
    long id =
        lower.endsWith(".txt") || lower.endsWith(".md")
            ? content.upload(principal.getName(), library, filename, file.getBytes())
            : imports.submit(principal.getName(), library, file);
    return save(principal, key, hash, id);
  }

  public Result transition(
      ApiCredentialPrincipal principal,
      long library,
      long id,
      String requestKey,
      long version,
      String action) {
    if (version < 0
        || id < 1
        || action == null
        || !Set.of("submit", "approve", "reject", "publish").contains(action))
      throw new ApiException(400, "资料标识、版本或状态操作无效");
    long user =
        authorize(
            principal,
            library,
            action.equals("submit")
                ? "DOCUMENT_SUBMIT"
                : action.equals("publish") ? "DOCUMENT_PUBLISH" : "DOCUMENT_REVIEW");
    readable(principal, library, id, user);
    var document = repository.metadata(id);
    String role = repository.role(library, user);
    if (action.equals("submit")) {
      if (document.authorId() != user) throw ApiException.forbidden();
    } else if (action.equals("publish")) {
      if (document.authorId() != user || !repository.directPublish(document, user))
        throw ApiException.forbidden();
    } else if (!repository.has(library, user, "REVIEW") || document.authorId() == user) {
      throw ApiException.forbidden();
    }
    String key = key(requestKey);
    String hash =
        hash(
            "TRANSITION",
            Long.toString(library),
            Long.toString(id),
            Long.toString(version),
            action);
    Result replay = replay(principal, key, hash, library, user);
    if (replay != null) return replay;
    content.transition(principal.getName(), id, version, action);
    return save(principal, key, hash, id);
  }
}
