package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LibraryPermissionService {
  public record Permission(String key, String label, String description) {}

  public record Template(String key, String label, List<String> permissions) {}

  public record Dictionary(List<Permission> permissions, List<Template> templates) {}

  private record Visibility(String type, boolean enterpriseVisible, long version) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final AuditService audit;

  public LibraryPermissionService(
      JdbcTemplate jdbc, ContentRepository content, AccountService accounts, AuditService audit) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.audit = audit;
  }

  public Dictionary dictionary() {
    return new Dictionary(
        List.of(
            new Permission("READ", "阅读", "阅读授权库中的资料，仍受文档访问范围和来源权限限制"),
            new Permission("EDIT", "编辑", "导入、分类、修订资料并提交审核"),
            new Permission("REVIEW", "审核", "审核他人提交的资料，禁止自审"),
            new Permission("PUBLISH", "直接发布", "库启用直接发布后，配合编辑权限发布本人资料"),
            new Permission("DOWNLOAD", "下载", "下载可访问资料的原件"),
            new Permission("MANAGE", "管理", "配置知识库、成员权限和负责人")),
        List.of(
            new Template("READER", "阅读者", List.of("READ")),
            new Template("EDITOR", "编辑者", List.of("READ", "EDIT")),
            new Template("REVIEWER", "审核者", List.of("READ", "REVIEW")),
            new Template("CONTRIBUTOR", "编辑与审核", List.of("READ", "EDIT", "REVIEW")),
            new Template("PUBLISHER", "直接发布者", List.of("READ", "EDIT", "PUBLISH"))));
  }

  private long manager(String actor, long library) {
    var a = accounts.require(actor);
    if (a.mustChangePassword()) throw ApiException.forbidden();
    content.requireManage(library, a.id());
    return a.id();
  }

  public List<ContentRepository.Library> manageable(String actor) {
    var a = accounts.require(actor);
    if (a.mustChangePassword()) throw ApiException.forbidden();
    return content.manageable(a.id());
  }

  @Transactional
  public void member(String actor, long library, long user, List<String> permissions) {
    content.lock(library);
    manager(actor, library);
    content.requireWritable(library);
    if (permissions == null
        || permissions.isEmpty()
        || permissions.size() > 6
        || new HashSet<>(permissions).size() != permissions.size()
        || !permissions.contains("READ")
        || !Set.of("READ", "EDIT", "REVIEW", "PUBLISH", "DOWNLOAD", "MANAGE")
            .containsAll(permissions)) throw new ApiException(400, "请选择有效且不重复的权限，成员必须包含阅读权限");
    String role =
        permissions.contains("EDIT")
            ? (permissions.contains("REVIEW") ? "REVIEWER" : "EDITOR")
            : "READER";
    content.setMember(library, user, role, permissions.contains("DOWNLOAD"));
    jdbc.update(
        "UPDATE library_member SET can_edit=?,can_review=?,can_publish=?,can_manage=? WHERE"
            + " library_id=? AND user_id=?",
        permissions.contains("EDIT"),
        permissions.contains("REVIEW"),
        permissions.contains("PUBLISH"),
        permissions.contains("MANAGE"),
        library,
        user);
    jdbc.update("UPDATE knowledge_library SET version=version+1 WHERE id=?", library);
    audit.record(
        actor,
        "MEMBER_PERMISSIONS_UPDATED",
        "LIBRARY",
        library + ":" + user + ":" + String.join(",", permissions));
  }

  @Transactional
  public void mode(String actor, long library, String mode, long version) {
    content.lock(library);
    manager(actor, library);
    content.requireWritable(library);
    if (mode == null || !Set.of("INDEPENDENT_REVIEW", "DIRECT_PUBLISH").contains(mode))
      throw new ApiException(400, "发布模式无效");
    if ("INDEPENDENT_REVIEW".equals(mode)) content.requireReviewableLibrary(library);
    if (jdbc.update(
            "UPDATE knowledge_library SET publish_mode=?,version=version+1 WHERE id=? AND"
                + " version=?",
            mode,
            library,
            version)
        != 1) throw ApiException.conflict();
    audit.record(actor, "LIBRARY_PUBLISH_MODE_UPDATED", "LIBRARY", library + ":" + mode);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void enterpriseVisibility(
      String actor, long sessionVersion, long library, String scope, long version) {
    verifyEnterpriseAdmin(actor, sessionVersion);
    boolean enterpriseVisible = switch (scope == null ? "" : scope) {
      case "ENTERPRISE_MEMBERS" -> true;
      case "EXPLICIT_MEMBERS" -> false;
      default -> throw new ApiException(400, "请选择有效的企业共享库可见范围");
    };

    // Account changes take the same organization lock before locking affected libraries.
    content.lockOrganization();
    content.lock(library);
    var account = verifyEnterpriseAdmin(actor, sessionVersion);
    content.requireManage(library, account.id());
    content.requireWritable(library);
    var current = jdbc.queryForObject(
        "SELECT library_type,enterprise_visible,version FROM knowledge_library WHERE id=?",
        (row, index) -> new Visibility(row.getString(1), row.getBoolean(2), row.getLong(3)),
        library);
    if (!"ENTERPRISE".equals(current.type()))
      throw new ApiException(400, "只有企业共享库可以调整此范围");
    if (current.version() != version) throw ApiException.conflict();
    if (current.enterpriseVisible() == enterpriseVisible) return;

    if (jdbc.update(
            "UPDATE knowledge_library SET enterprise_visible=?,version=version+1 WHERE id=? AND version=?",
            enterpriseVisible, library, version) != 1) throw ApiException.conflict();
    audit.record(
        actor,
        enterpriseVisible ? "LIBRARY_ENTERPRISE_VISIBILITY_WIDENED" : "LIBRARY_ENTERPRISE_VISIBILITY_RESTRICTED",
        "LIBRARY",
        library);
  }

  private AccountService.Account verifyEnterpriseAdmin(String actor, long sessionVersion) {
    var account = accounts.require(actor);
    if (account.authVersion() != sessionVersion)
      throw new ApiException(401, "会话已失效，请重新登录");
    if (account.mustChangePassword() || !"ADMIN".equals(account.systemRole()))
      throw ApiException.forbidden();
    return account;
  }
}
