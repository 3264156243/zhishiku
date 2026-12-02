package cn.zhixu.knowledge.content;

import static cn.zhixu.knowledge.content.ContentRepository.*;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.integration.WebhookService;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ContentService {
  public record LibraryCreationOption(
      String libraryType, List<String> visibilities, List<Long> departmentIds) {}

  public record LibraryCreationOptions(List<LibraryCreationOption> types) {}

  private final ContentRepository repository;
  private final cn.zhixu.knowledge.search.SearchIndexRepository searchIndex;
  private final DocumentMetadataService metadata;
  private final cn.zhixu.knowledge.search.FulltextSearchService fulltext;
  private final AccountService accounts;
  private final AuditService audit;
  private final RevisionService revisions;
  private final WebhookService webhooks;
  private final ReviewWorkflowService reviewWorkflow;
  private final cn.zhixu.knowledge.storage.LocalObjectStore storage;

  public ContentService(
      ContentRepository r,
      AccountService a,
      AuditService b,
      RevisionService revisions,
      cn.zhixu.knowledge.storage.LocalObjectStore storage,
      cn.zhixu.knowledge.search.SearchIndexRepository searchIndex,
      DocumentMetadataService metadata,
      cn.zhixu.knowledge.search.FulltextSearchService fulltext,
      WebhookService webhooks,
      ReviewWorkflowService reviewWorkflow) {
    repository = r;
    accounts = a;
    audit = b;
    this.revisions = revisions;
    this.storage = storage;
    this.searchIndex = searchIndex;
    this.metadata = metadata;
    this.fulltext = fulltext;
    this.webhooks = webhooks;
    this.reviewWorkflow = reviewWorkflow;
  }

  public List<Library> libraries(String actor) {
    return repository.libraries(accounts.require(actor).id());
  }

  @Transactional
  public long createLibrary(String actor, String name, String description) {
    return createLibrary(actor, name, description, null, null, null);
  }

  public LibraryCreationOptions libraryCreationOptions(String actor) {
    var account = libraryCreator(actor);
    var options = new ArrayList<LibraryCreationOption>();
    options.add(new LibraryCreationOption("PERSONAL", List.of("OWNER_ONLY"), List.of()));
    if ("ADMIN".equals(account.systemRole())) {
      var departments = repository.departmentIds();
      if (!departments.isEmpty())
        options.add(
            new LibraryCreationOption("DEPARTMENT", List.of("DEPARTMENT_MEMBERS"), departments));
      options.add(
          new LibraryCreationOption(
              "ENTERPRISE", List.of("EXPLICIT_MEMBERS", "ENTERPRISE_MEMBERS"), List.of()));
    }
    return new LibraryCreationOptions(List.copyOf(options));
  }

  private AccountService.Account libraryCreator(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    return account;
  }

  @Transactional
  public long createLibrary(
      String actor,
      String name,
      String description,
      String type,
      Long departmentId,
      String visibility) {
    var account = libraryCreator(actor);
    name = name.strip();
    if (name.isBlank() || name.codePointCount(0, name.length()) > 100)
      throw new ApiException(400, "知识库名称需1至100字符");
    String libraryType = type == null ? "LEGACY" : type;
    String allowedVisibility =
        switch (libraryType) {
          case "LEGACY" -> "EXPLICIT_MEMBERS";
          case "PERSONAL" -> "OWNER_ONLY";
          case "DEPARTMENT" -> "DEPARTMENT_MEMBERS";
          case "ENTERPRISE" -> {
            if (!"ADMIN".equals(account.systemRole())) throw ApiException.forbidden();
            if (visibility == null
                || !Set.of("EXPLICIT_MEMBERS", "ENTERPRISE_MEMBERS").contains(visibility))
              throw new ApiException(400, "请选择企业共享库的可见范围");
            yield visibility;
          }
          default -> throw new ApiException(400, "知识库类型无效");
        };
    if (visibility != null && !allowedVisibility.equals(visibility))
      throw new ApiException(400, "知识库归属或可见范围与类型不符");
    if (Set.of("DEPARTMENT", "ENTERPRISE").contains(libraryType)) {
      if (!"ADMIN".equals(account.systemRole())) throw ApiException.forbidden();
      repository.lockOrganization();
      // Serialize institutional creation with account and organization changes.
      account = libraryCreator(actor);
      if (!"ADMIN".equals(account.systemRole())) throw ApiException.forbidden();
    }
    if ("DEPARTMENT".equals(libraryType)) {
      if (departmentId == null || departmentId < 1) throw new ApiException(400, "请选择所属部门");
      if (!repository.departmentExists(departmentId)) throw new ApiException(400, "部门不存在");
    } else if (departmentId != null) {
      throw new ApiException(400, "该类型的知识库无需指定所属部门");
    }
    long id =
        repository.createLibrary(
            name,
            description.strip(),
            account.id(),
            libraryType,
            departmentId,
            "ENTERPRISE_MEMBERS".equals(allowedVisibility));
    audit.record(actor, "LIBRARY_CREATED", "LIBRARY", id);
    if ("ENTERPRISE_MEMBERS".equals(allowedVisibility))
      audit.record(actor, "LIBRARY_ENTERPRISE_READ_ENABLED", "LIBRARY", id);
    return id;
  }

  private String role(String actor, long library) {
    return repository.role(library, accounts.require(actor).id());
  }

  private void owner(String actor, long library) {
    repository.requireManage(library, accounts.require(actor).id());
  }

  public List<Member> members(String actor, long library) {
    owner(actor, library);
    return repository.members(library);
  }

  public List<Candidate> candidates(String actor, long library, String query) {
    owner(actor, library);
    String normalized = query.strip();
    if (normalized.length() < 2) return List.of();
    if (normalized.length() > 64) throw new ApiException(400, "成员搜索词不能超过64字符");
    return repository.candidates(normalized);
  }

  @Transactional
  public void member(String actor, long library, long user, String role) {
    member(actor, library, user, role, null);
  }

  @Transactional
  public void member(String actor, long library, long user, String role, Boolean canDownload) {
    repository.lock(library);
    owner(actor, library);
    if (!Set.of("READER", "EDITOR", "REVIEWER").contains(role))
      throw new ApiException(400, "不支持的成员角色");
    repository.setMember(library, user, role, canDownload);
    audit.record(actor, "MEMBER_GRANTED_" + role, "LIBRARY", library);
  }

  @Transactional
  public void revoke(String actor, long library, long user) {
    repository.lock(library);
    owner(actor, library);
    repository.removeMember(library, user);
    audit.record(actor, "MEMBER_REVOKED", "LIBRARY", library);
  }

  public List<Summary> documents(String actor, long library) {
    role(actor, library);
    return repository.documents(library, accounts.require(actor).id());
  }

  public Document read(String actor, long id) {
    long user = accounts.require(actor).id();
    repository.requireReadable(id, user);
    Document document = repository.document(id);
    repository.requireReadable(id, user);
    if ("ADMIN".equals(accounts.require(actor).systemRole()))
      audit.record(actor, "ADMIN_DOCUMENT_READ", "DOCUMENT", id);
    return document;
  }

  public List<Summary> search(String actor, String query) {
    return fulltext.search(actor, query, null, null, null, 1, 50, "exact").items().stream()
        .map(
            d ->
                new Summary(
                    d.id(),
                    d.libraryId(),
                    d.authorId(),
                    d.title(),
                    d.filename(),
                    d.status(),
                    d.version(),
                    d.byteSize(),
                    d.parseState()))
        .toList();
  }

  public List<Summary> documents(String actor, long library, Long folder, Long tag) {
    role(actor, library);
    return repository.documents(library, accounts.require(actor).id(), folder, tag);
  }

  @Transactional
  public long upload(String actor, long library, String filename, byte[] bytes) {
    repository.lock(library);
    String role = role(actor, library);
    if (!repository.has(library, accounts.require(actor).id(), "EDIT"))
      throw ApiException.forbidden();
    repository.requireWritable(library);
    var parsed = TextDocument.inspect(filename, bytes);
    repository.requireNewContent(library, parsed.sha256());
    repository.checkNewDocumentQuota(library, bytes.length);
    var source = parsed.store(bytes, storage);
    long id =
        repository.createDocument(
            library,
            accounts.require(actor).id(),
            parsed.title(),
            filename,
            parsed.text(),
            source.inlineBytes(),
            parsed.sha256(),
            source.objectKey(),
            bytes.length);
    audit.record(actor, "DOCUMENT_IMPORTED", "DOCUMENT", id);
    return id;
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void transition(String actor, long id, long version, String action) {
    transition(actor, id, version, action, null);
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void transition(String actor, long id, long version, String action, String reason) {
    transition(actor, id, version, action, reason, null);
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void transition(
      String actor, long id, long version, String action, String reason, Long reviewerId) {
    reason = ReviewQueue.rejectionReason(action, reason);
    if (reviewerId != null && !"submit".equals(action))
      throw new ApiException(400, "只能在提交审核时指定审核人");
    var doc = repository.metadata(id);
    repository.lock(doc.libraryId());
    doc = repository.metadata(id);
    String role = role(actor, doc.libraryId());
    long user = accounts.require(actor).id();
    repository.requireWritable(doc.libraryId());
    repository.requireReadable(id, user);
    switch (action) {
      case "submit" -> {
        if (doc.authorId() != user || !repository.has(doc.libraryId(), user, "EDIT"))
          throw ApiException.forbidden();
        repository.requireReviewableLibrary(doc.libraryId());
        repository.transition(id, version, "DRAFT", "PENDING", null);
      }
      case "publish" -> {
        if (doc.authorId() != user || !repository.directPublish(doc.libraryId(), user))
          throw ApiException.forbidden();
        repository.transition(id, version, "DRAFT", "PUBLISHED", null);
      }
      case "approve", "reject" -> {
        if (!repository.has(doc.libraryId(), user, "REVIEW") || doc.authorId() == user)
          throw ApiException.forbidden();
        reviewWorkflow.requireDecision(actor, id, 0);
        repository.transition(
            id, version, "PENDING", action.equals("approve") ? "PUBLISHED" : "DRAFT", reason);
      }
      default -> throw new ApiException(400, "不支持的状态操作");
    }
    if ("submit".equals(action)) reviewWorkflow.submitted(actor, id, 0, reviewerId);
    else reviewWorkflow.completed(actor, id, 0, action, reason, version + 1);
    if (Set.of("approve", "publish").contains(action)) {
      revisions.capturePublished(id);
      searchIndex.rebuild(id);
      metadata.touch(id);
    }
    audit.record(actor, "DOCUMENT_" + action.toUpperCase(java.util.Locale.ROOT), "DOCUMENT", id);
    if (Set.of("approve", "publish").contains(action))
      webhooks.enqueue(doc.libraryId(), id, WebhookService.Kind.DOCUMENT_APPROVED);
    else if (action.equals("reject"))
      webhooks.enqueue(doc.libraryId(), id, WebhookService.Kind.DOCUMENT_REJECTED);
  }
}
