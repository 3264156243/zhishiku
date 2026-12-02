package cn.zhixu.knowledge.integration;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.LibraryMembershipSql;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.processing.TaskService;
import cn.zhixu.knowledge.search.FulltextSearchService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class OpenKnowledgeService {
  public record Library(long id, String name, String description, String state, long version) {}

  public record Page<T>(List<T> items, Long nextBefore) {}

  public record Document(
      long id,
      long libraryId,
      String title,
      String filename,
      String status,
      String parseState,
      long version,
      long contentRevision,
      String content) {}

  public record ParseTask(
      long id, long documentId, String state, int attempts, long version, Instant updatedAt) {}

  public record Processing(long documentId, String parseState, ParseTask task) {}

  private final ApiCredentialService credentials;
  private final ContentRepository repository;
  private final ContentService content;
  private final AccountService accounts;
  private final FulltextSearchService search;
  private final JdbcTemplate jdbc;
  private final TaskService tasks;

  public OpenKnowledgeService(
      ApiCredentialService credentials,
      ContentRepository repository,
      ContentService content,
      AccountService accounts,
      FulltextSearchService search,
      JdbcTemplate jdbc,
      TaskService tasks) {
    this.credentials = credentials;
    this.repository = repository;
    this.content = content;
    this.accounts = accounts;
    this.search = search;
    this.jdbc = jdbc;
    this.tasks = tasks;
  }

  private long library(ApiCredentialPrincipal principal, String scope, long library) {
    if (library < 1) throw new ApiException(400, "知识库标识需为正整数");
    credentials.authorize(principal, scope, library);
    repository.lock(library);
    long user = accounts.require(principal.getName()).id();
    repository.role(library, user);
    return user;
  }

  public List<Library> libraries(ApiCredentialPrincipal principal) {
    credentials.authorize(principal, "LIBRARY_READ", null);
    long user = accounts.require(principal.getName()).id();
    List<Library> result = new ArrayList<>();
    for (long id : credentials.allowedLibraries(principal)) {
      repository.lock(id);
      // Membership is checked on every request. A revoked library is omitted without its name.
      var rows =
          jdbc.query(
              "SELECT l.id,l.name,l.description,l.state,l.version FROM knowledge_library l JOIN"
                  + LibraryMembershipSql.FOR_USER
                  + " m ON m.library_id=l.id WHERE l.id=? AND"
                  + " l.state<>'DELETED'",
              (r, i) ->
                  new Library(
                      r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5)),
              user,
              user,
              id);
      result.addAll(rows);
    }
    credentials.used(principal, "LIBRARIES_READ");
    return result;
  }

  public Page<ContentRepository.Summary> documents(
      ApiCredentialPrincipal principal, long library, Long before, int size) {
    long user = library(principal, "DOCUMENT_READ", library);
    if (size < 1 || size > 50 || before != null && before < 1)
      throw new ApiException(400, "每页数量需1至50，游标需为正整数");
    var rows = repository.documentsPage(library, user, before, size + 1, principal.credentialId());
    Long next = rows.size() > size ? rows.get(size - 1).id() : null;
    var items = rows.size() > size ? rows.subList(0, size) : rows;
    credentials.used(principal, "DOCUMENTS_READ");
    return new Page<>(items, next);
  }

  public Document document(ApiCredentialPrincipal principal, long library, long id) {
    readableDocument(principal, library, id);
    var d = content.read(principal.getName(), id);
    credentials.used(principal, "DOCUMENT_READ");
    return new Document(
        d.id(),
        d.libraryId(),
        d.title(),
        d.filename(),
        d.status(),
        d.parseState(),
        d.version(),
        d.contentRevision(),
        d.content());
  }

  public Processing processing(ApiCredentialPrincipal principal, long library, long id) {
    var document = readableDocument(principal, library, id);
    var task = tasks.initialForDocument(principal.getName(), id);
    credentials.used(principal, "DOCUMENT_PROCESSING_READ");
    return new Processing(
        id,
        document.parseState(),
        task == null
            ? null
            : new ParseTask(
                task.id(),
                task.documentId(),
                task.state(),
                task.attempts(),
                task.version(),
                task.updatedAt()));
  }

  private ContentRepository.Document readableDocument(
      ApiCredentialPrincipal principal, long library, long id) {
    long user = library(principal, "DOCUMENT_READ", library);
    repository.requireReadable(id, user);
    var metadata = repository.metadata(id);
    if (metadata.libraryId() != library) throw ApiException.hidden();
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM knowledge_document d WHERE d.id=? AND "
                + cn.zhixu.knowledge.content.DocumentProvenanceSql.withinCredential("d"),
            Long.class,
            id,
            principal.credentialId())
        != 1) throw ApiException.hidden();
    return metadata;
  }

  public FulltextSearchService.Result search(
      ApiCredentialPrincipal principal,
      long library,
      String query,
      int page,
      int size,
      String mode) {
    library(principal, "SEARCH", library);
    if (query == null || query.isBlank()) throw new ApiException(400, "请提供非空搜索词q");
    var result =
        search.searchForCredential(
            principal.getName(),
            query,
            library,
            null,
            null,
            page,
            size,
            mode,
            FulltextSearchService.Filters.defaults(),
            principal.credentialId());
    credentials.used(principal, "SEARCH");
    return result;
  }
}
