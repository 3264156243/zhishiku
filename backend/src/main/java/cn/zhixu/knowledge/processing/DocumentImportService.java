package cn.zhixu.knowledge.processing;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.storage.LocalObjectStore;
import java.io.IOException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

@Service
public class DocumentImportService {
  private final ContentRepository content;
  private final AccountService accounts;
  private final LocalObjectStore storage;
  private final JdbcTemplate jdbc;
  private final AuditService audit;

  public DocumentImportService(
      ContentRepository content,
      AccountService accounts,
      LocalObjectStore storage,
      JdbcTemplate jdbc,
      AuditService audit) {
    this.content = content;
    this.accounts = accounts;
    this.storage = storage;
    this.jdbc = jdbc;
    this.audit = audit;
  }

  @Transactional(rollbackFor = IOException.class)
  public long submit(String actor, long library, MultipartFile file) throws IOException {
    long user = accounts.require(actor).id();
    content.lock(library);
    if (!content.has(library, user, "EDIT")) throw ApiException.forbidden();
    content.requireWritable(library);
    if (file.getSize() <= 0 || file.getSize() > 100L * 1024 * 1024)
      throw new ApiException(400, "单文件须非空且不超过100MiB");
    content.checkNewDocumentQuota(library, file.getSize());
    var object = storage.put(file.getInputStream());
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status != STATUS_COMMITTED) storage.remove(object.key());
          }
        });
    var format = DocumentFormat.inspect(file.getOriginalFilename(), storage.path(object.key()));
    content.requireNewContent(library, object.sha256());
    content.checkQuota(library, object.size());
    String name = file.getOriginalFilename();
    String title = name.substring(0, name.lastIndexOf('.')).strip();
    if (title.isEmpty() || title.length() > 200) throw new ApiException(400, "文件标题需1至200字符");
    long id =
        content.insert(
            """
            INSERT INTO knowledge_document(library_id,author_id,title,filename,content,original_data,sha256,byte_size,
                object_key,media_type,parse_state) VALUES (?,?,?,?,?,?,?,?,?,?,'QUEUED')
            """,
            library,
            user,
            title,
            name,
            "",
            new byte[0],
            object.sha256(),
            object.size(),
            object.key(),
            format.mediaType());
    jdbc.update(
        "UPDATE knowledge_library SET used_bytes=used_bytes+?,version=version+1 WHERE id=?",
        object.size(),
        library);
    jdbc.update(
        "INSERT INTO document_task(document_id,actor_id,format,source_object_key,source_filename)"
            + " VALUES (?,?,?,?,?)",
        id,
        user,
        format.extension(),
        object.key(),
        name);
    audit.record(actor, "DOCUMENT_QUEUED", "DOCUMENT", id);
    return id;
  }
}
