package cn.zhixu.knowledge.processing;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.storage.LocalObjectStore;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

@Service
public class UploadService {
  public record Session(
      String id,
      long libraryId,
      String filename,
      long byteSize,
      String sha256,
      int chunkSize,
      int chunkCount,
      String state,
      Long documentId,
      Instant expiresAt,
      List<Integer> received) {}

  private record Row(
      String id,
      long library,
      long actor,
      String filename,
      long size,
      String sha,
      int chunkSize,
      int chunkCount,
      String state,
      Long document,
      Instant expires) {}

  private record Chunk(int number, String key, long size) {}

  private static final org.slf4j.Logger LOG =
      org.slf4j.LoggerFactory.getLogger(UploadService.class);
  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final ContentService texts;
  private final DocumentImportService imports;
  private final AccountService accounts;
  private final LocalObjectStore storage;
  private final AuditService audit;
  private final int chunkSize;
  private final org.springframework.transaction.support.TransactionTemplate cleanupTransaction;

  public UploadService(
      JdbcTemplate jdbc,
      ContentRepository content,
      ContentService texts,
      DocumentImportService imports,
      AccountService accounts,
      LocalObjectStore storage,
      AuditService audit,
      @Value("${knowledge.upload.chunk-size:4194304}") int chunkSize,
      org.springframework.transaction.PlatformTransactionManager transactionManager) {
    if (chunkSize < 1024 || chunkSize > 8 * 1024 * 1024)
      throw new IllegalArgumentException("Invalid upload chunk size");
    this.jdbc = jdbc;
    this.content = content;
    this.texts = texts;
    this.imports = imports;
    this.accounts = accounts;
    this.storage = storage;
    this.audit = audit;
    this.chunkSize = chunkSize;
    this.cleanupTransaction =
        new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    this.cleanupTransaction.setPropagationBehavior(
        org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  private Row row(String id) {
    var rows =
        jdbc.query(
            "SELECT * FROM upload_session WHERE id=?",
            (value, index) ->
                new Row(
                    value.getString("id"),
                    value.getLong("library_id"),
                    value.getLong("actor_id"),
                    value.getString("filename"),
                    value.getLong("byte_size"),
                    value.getString("sha256"),
                    value.getInt("chunk_size"),
                    value.getInt("chunk_count"),
                    value.getString("state"),
                    value.getObject("document_id", Long.class),
                    value.getTimestamp("expires_at").toInstant()),
            id);
    if (rows.isEmpty()) throw ApiException.hidden();
    return rows.getFirst();
  }

  private Row authorized(String actor, String id, boolean writable) {
    Row initial = row(id);
    content.lock(initial.library());
    Row session = row(id);
    long user = accounts.require(actor).id();
    if (session.actor() != user) throw ApiException.hidden();
    if (!content.has(session.library(), user, "EDIT")) throw ApiException.forbidden();
    if (writable) content.requireWritable(session.library());
    return session;
  }

  private Session view(Row row) {
    return new Session(
        row.id(),
        row.library(),
        row.filename(),
        row.size(),
        row.sha(),
        row.chunkSize(),
        row.chunkCount(),
        row.state(),
        row.document(),
        row.expires(),
        jdbc.query(
            "SELECT chunk_number FROM upload_chunk WHERE session_id=? ORDER BY chunk_number",
            (value, index) -> value.getInt(1),
            row.id()));
  }

  @Transactional
  public List<Session> list(String actor, long library) {
    content.role(library, accounts.require(actor).id());
    var ids =
        jdbc.query(
            "SELECT id FROM upload_session WHERE actor_id=? AND library_id=? AND state='OPEN' AND"
                + " expires_at>CURRENT_TIMESTAMP(6) ORDER BY created_at DESC LIMIT 10",
            (value, index) -> value.getString(1),
            accounts.require(actor).id(),
            library);
    return ids.stream().map(id -> view(row(id))).toList();
  }

  @Transactional
  public Session status(String actor, String id) {
    return view(authorized(actor, id, false));
  }

  @Transactional
  public Session begin(String actor, long library, String filename, long size, String sha) {
    content.lock(library);
    long user = accounts.require(actor).id();
    if (!content.has(library, user, "EDIT")) throw ApiException.forbidden();
    content.requireWritable(library);
    if (filename == null
        || filename.length() > 255
        || filename.contains("/")
        || filename.contains("\\")
        || !filename.toLowerCase(Locale.ROOT).matches(".+\\.(txt|md|pdf|docx|xlsx|pptx|png|jpe?g)"))
      throw new ApiException(400, "请选择支持的资料格式，文件名不能包含路径");
    if (size <= 0 || size > 100L * 1024 * 1024) throw new ApiException(400, "单文件须非空且不超过100MiB");
    if (sha == null || !sha.matches("[a-f0-9]{64}")) throw new ApiException(400, "文件SHA256校验值无效");
    var existing =
        jdbc.query(
            "SELECT id FROM upload_session WHERE actor_id=? AND library_id=? AND filename=? AND"
                + " byte_size=? AND sha256=? AND state='OPEN' AND expires_at>CURRENT_TIMESTAMP(6)",
            (value, index) -> value.getString(1),
            user,
            library,
            filename,
            size,
            sha);
    if (!existing.isEmpty()) return view(row(existing.getFirst()));
    content.requireNewContent(library, sha);
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM upload_session WHERE actor_id=? AND state='OPEN'",
            Long.class,
            user)
        >= 10) throw new ApiException(409, "最多保留10个未完成上传，请先完成或取消");
    content.checkNewDocumentQuota(library, size);
    String id = UUID.randomUUID().toString().replace("-", "");
    jdbc.update(
        "INSERT INTO"
            + " upload_session(id,library_id,actor_id,filename,byte_size,sha256,chunk_size,chunk_count,expires_at)"
            + " VALUES (?,?,?,?,?,?,?,?,?)",
        id,
        library,
        user,
        filename,
        size,
        sha,
        chunkSize,
        (int) ((size + chunkSize - 1) / chunkSize),
        Timestamp.from(Instant.now().plusSeconds(86400)));
    jdbc.update(
        "UPDATE knowledge_library SET reserved_bytes=reserved_bytes+?,version=version+1 WHERE id=?",
        size,
        library);
    audit.record(actor, "UPLOAD_STARTED", "LIBRARY", library);
    return view(row(id));
  }

  private void requireOpen(Row session) {
    if (!session.state().equals("OPEN") || !session.expires().isAfter(Instant.now()))
      throw new ApiException(409, "上传已结束或过期，请重新选择文件");
  }

  private AtomicBoolean retainOnCommit(String key) {
    var keep = new AtomicBoolean(false);
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status != STATUS_COMMITTED || !keep.get()) storage.remove(key);
          }
        });
    return keep;
  }

  @Transactional
  public void put(String actor, String id, int number, String sha, InputStream body) {
    Row session = authorized(actor, id, true);
    requireOpen(session);
    if (number < 0 || number >= session.chunkCount() || sha == null || !sha.matches("[a-f0-9]{64}"))
      throw new ApiException(400, "分片编号或校验值无效");
    long expected =
        Math.min(session.chunkSize(), session.size() - (long) number * session.chunkSize());
    var object = storage.put(body, expected);
    var keep = retainOnCommit(object.key());
    if (object.size() != expected || !object.sha256().equals(sha))
      throw new ApiException(400, "分片长度或SHA256不匹配，请检查文件后重试");
    var previous =
        jdbc.query(
            "SELECT sha256 FROM upload_chunk WHERE session_id=? AND chunk_number=?",
            (value, index) -> value.getString(1),
            id,
            number);
    if (!previous.isEmpty()) {
      if (!previous.getFirst().equals(sha)) throw new ApiException(409, "该分片已存在且内容不同，请取消后重新上传");
      return;
    }
    jdbc.update(
        "INSERT INTO upload_chunk(session_id,chunk_number,object_key,sha256,byte_size) VALUES"
            + " (?,?,?,?,?)",
        id,
        number,
        object.key(),
        sha,
        object.size());
    keep.set(true);
  }

  @Transactional(rollbackFor = IOException.class)
  public long complete(String actor, String id) throws IOException {
    Row session = authorized(actor, id, true);
    if (session.state().equals("COMPLETED")) {
      content.requireReadable(session.document(), accounts.require(actor).id());
      return session.document();
    }
    requireOpen(session);
    List<Chunk> chunks =
        jdbc.query(
            "SELECT chunk_number,object_key,byte_size FROM upload_chunk WHERE session_id=? ORDER BY"
                + " chunk_number",
            (value, index) -> new Chunk(value.getInt(1), value.getString(2), value.getLong(3)),
            id);
    if (chunks.size() != session.chunkCount()) throw new ApiException(409, "仍有分片未上传，请继续上传后合并");
    var streams = new ArrayList<InputStream>();
    LocalObjectStore.StoredObject merged;
    try {
      for (int index = 0; index < chunks.size(); index++) {
        if (chunks.get(index).number() != index) throw new ApiException(409, "分片序列不完整");
        streams.add(Files.newInputStream(storage.path(chunks.get(index).key())));
      }
      merged =
          storage.put(new SequenceInputStream(Collections.enumeration(streams)), session.size());
    } finally {
      for (var stream : streams) stream.close();
    }
    retainOnCommit(merged.key());
    if (merged.size() != session.size() || !merged.sha256().equals(session.sha()))
      throw new ApiException(409, "完整文件校验失败，请取消本次上传并重新选择文件");
    content.requireNewContent(session.library(), merged.sha256());
    // Replace the reservation with the document under the same library lock and transaction.
    jdbc.update("UPDATE upload_session SET state='COMPLETED' WHERE id=?", id);
    jdbc.update(
        "UPDATE knowledge_library SET reserved_bytes=reserved_bytes-? WHERE id=?",
        session.size(),
        session.library());
    String lower = session.filename().toLowerCase(Locale.ROOT);
    long document =
        lower.endsWith(".txt") || lower.endsWith(".md")
            ? texts.upload(actor, session.library(), session.filename(), storage.read(merged.key()))
            : imports.submit(
                actor,
                session.library(),
                new StoredFile(session.filename(), merged.size(), storage.path(merged.key())));
    jdbc.update("UPDATE upload_session SET document_id=? WHERE id=?", document, id);
    cleanAfterCommit(id);
    audit.record(actor, "UPLOAD_COMPLETED", "DOCUMENT", document);
    return document;
  }

  @Transactional
  public void cancel(String actor, String id) {
    Row session = authorized(actor, id, false);
    if (session.state().equals("COMPLETED")) throw new ApiException(409, "上传已完成，请使用资料回收功能");
    if (session.state().equals("OPEN")) {
      finish(session, "CANCELLED");
      audit.record(actor, "UPLOAD_CANCELLED", "LIBRARY", session.library());
    }
    cleanAfterCommit(id);
  }

  private void finish(Row session, String state) {
    jdbc.update(
        "UPDATE upload_session SET state=? WHERE id=? AND state='OPEN'", state, session.id());
    jdbc.update(
        "UPDATE knowledge_library SET reserved_bytes=reserved_bytes-?,version=version+1 WHERE id=?",
        session.size(),
        session.library());
  }

  @Transactional
  public void expire(String id) {
    Row initial = row(id);
    content.lock(initial.library());
    Row session = row(id);
    if (session.state().equals("OPEN") && !session.expires().isAfter(Instant.now()))
      finish(session, "EXPIRED");
    if (!row(id).state().equals("OPEN")) cleanAfterCommit(id);
  }

  public List<String> pendingCleanup() {
    return jdbc.query(
        "SELECT id FROM upload_session WHERE (state='OPEN' AND expires_at<=CURRENT_TIMESTAMP(6)) OR"
            + " (state<>'OPEN' AND EXISTS(SELECT 1 FROM upload_chunk c WHERE"
            + " c.session_id=upload_session.id)) ORDER BY created_at LIMIT 100",
        (value, index) -> value.getString(1));
  }

  private void cleanAfterCommit(String id) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            try {
              cleanupTransaction.executeWithoutResult(
                  status -> {
                    var keys =
                        jdbc.query(
                            "SELECT object_key FROM upload_chunk WHERE session_id=?",
                            (value, index) -> value.getString(1),
                            id);
                    for (String key : keys) storage.remove(key);
                    jdbc.update("DELETE FROM upload_chunk WHERE session_id=?", id);
                  });
            } catch (RuntimeException failure) {
              LOG.warn("Upload chunk cleanup deferred for a later maintenance pass");
            }
          }
        });
  }

  private record StoredFile(String name, long size, Path path) implements MultipartFile {
    @Override
    public String getName() {
      return "file";
    }

    @Override
    public String getOriginalFilename() {
      return name;
    }

    @Override
    public String getContentType() {
      return "application/octet-stream";
    }

    @Override
    public boolean isEmpty() {
      return size == 0;
    }

    @Override
    public long getSize() {
      return size;
    }

    @Override
    public byte[] getBytes() throws IOException {
      return Files.readAllBytes(path);
    }

    @Override
    public InputStream getInputStream() throws IOException {
      return Files.newInputStream(path);
    }

    @Override
    public void transferTo(java.io.File target) throws IOException {
      Files.copy(path, target.toPath());
    }
  }
}
