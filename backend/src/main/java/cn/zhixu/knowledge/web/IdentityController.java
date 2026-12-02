package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.audit.ScopedAuditService;
import cn.zhixu.knowledge.identity.AccountService;
import cn.zhixu.knowledge.identity.CredentialService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.security.Principal;
import java.util.Map;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class IdentityController {
  private final AccountService accounts;
  private final AuditService audit;
  private final CredentialService credentials;
  private final ScopedAuditService scopedAudit;

  public IdentityController(
      AccountService a, AuditService b, CredentialService c, ScopedAuditService d) {
    accounts = a;
    audit = b;
    credentials = c;
    scopedAudit = d;
  }

  @GetMapping("/auth/csrf")
  public Map<String, String> csrf(CsrfToken token) {
    return Map.of("token", token.getToken(), "headerName", token.getHeaderName());
  }

  @GetMapping("/auth/me")
  public Object me(Principal p) {
    var u = accounts.require(p.getName());
    var result = new java.util.LinkedHashMap<String, Object>();
    result.put("id", u.id());
    result.put("username", u.username());
    result.put("displayName", u.displayName());
    result.put("systemRole", u.systemRole());
    result.put("enabled", u.enabled());
    result.put("departmentId", u.departmentId());
    result.put("mustChangePassword", u.mustChangePassword());
    result.put("auditReader", scopedAudit.hasScope(p.getName()));
    return result;
  }

  public record CreateUser(
      @NotBlank @Size(max = 64) String username,
      @NotBlank @Size(max = 100) String displayName,
      @NotBlank @Size(max = 72) String password,
      Long departmentId) {}

  public record Enabled(boolean enabled) {}

  public record Profile(
      @NotBlank @Size(max = 100) String displayName,
      Long departmentId,
      @jakarta.validation.constraints.PositiveOrZero long version) {}

  public record PasswordChange(
      @NotBlank @Size(max = 200) String currentPassword,
      @NotBlank @Size(max = 72) String newPassword) {}

  public record PasswordReset(@NotBlank @Size(max = 72) String newPassword) {}

  @GetMapping("/admin/users")
  public Object users(Principal p) {
    return accounts.list(p.getName());
  }

  @PostMapping("/admin/users")
  public void create(Principal p, @Valid @RequestBody CreateUser r) {
    accounts.create(p.getName(), r.username(), r.displayName(), r.password(), r.departmentId());
  }

  @PatchMapping("/admin/users/{id}/enabled")
  public void enabled(Principal p, @PathVariable long id, @RequestBody Enabled r) {
    accounts.enabled(p.getName(), id, r.enabled());
  }

  @PutMapping("/admin/users/{id}")
  public void profile(Principal p, @PathVariable long id, @Valid @RequestBody Profile r) {
    accounts.updateProfile(p.getName(), id, r.displayName(), r.departmentId(), r.version());
  }

  @PostMapping("/admin/users/{id}/logout")
  public void forceLogout(Principal p, @PathVariable long id) {
    accounts.forceLogout(p.getName(), id);
  }

  @PostMapping("/admin/users/{id}/password")
  public void resetPassword(
      Principal p, @PathVariable long id, @Valid @RequestBody PasswordReset r) {
    credentials.reset(p.getName(), id, r.newPassword());
  }

  @PostMapping("/auth/password")
  public void changePassword(
      Principal p, @Valid @RequestBody PasswordChange r, HttpServletRequest request) {
    credentials.change(p.getName(), r.currentPassword(), r.newPassword());
    SecurityContextHolder.clearContext();
    var session = request.getSession(false);
    if (session != null) session.invalidate();
  }

  @GetMapping("/admin/audit")
  public Object audit(Principal p) {
    accounts.requireAdmin(p.getName());
    return audit.recent();
  }

  @GetMapping("/system")
  public Object system() {
    return Map.of(
        "version", "0.1.0", "stage", "M1 身份与受控内容基础", "modelConnected", false, "database", "MySQL");
  }
}
