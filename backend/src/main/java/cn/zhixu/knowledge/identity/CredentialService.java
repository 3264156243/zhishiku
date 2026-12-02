package cn.zhixu.knowledge.identity;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CredentialService {
  private final JdbcTemplate jdbc;
  private final AccountService accounts;
  private final PasswordEncoder encoder;
  private final AuditService audit;

  public CredentialService(
      JdbcTemplate jdbc, AccountService accounts, PasswordEncoder encoder, AuditService audit) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.encoder = encoder;
    this.audit = audit;
  }

  @Transactional
  public void change(String actor, String currentPassword, String newPassword) {
    var account = accounts.require(actor);
    accounts.lockAuthorization(account.id(), null);
    account = accounts.require(actor);
    String currentHash = lockHash(account.id());
    if (!encoder.matches(currentPassword, currentHash)) {
      throw new ApiException(400, "当前密码不正确");
    }
    replace(account.id(), currentHash, newPassword, false);
    audit.record(actor, "PASSWORD_CHANGED", "USER", account.id());
  }

  @Transactional
  public void reset(String actor, long userId, String newPassword) {
    accounts.requireAdmin(actor);
    accounts.lockAuthorization(userId, null);
    accounts.requireAdmin(actor);
    if (accounts.require(actor).id() == userId) {
      throw new ApiException(400, "请通过账号安全修改自己的密码");
    }
    String currentHash = lockHash(userId);
    replace(userId, currentHash, newPassword, true);
    audit.record(actor, "PASSWORD_RESET", "USER", userId);
  }

  private String lockHash(long userId) {
    var hashes =
        jdbc.query(
            "SELECT password_hash FROM app_user WHERE id=? FOR UPDATE",
            (row, index) -> row.getString(1),
            userId);
    if (hashes.isEmpty()) {
      throw ApiException.hidden();
    }
    return hashes.getFirst();
  }

  private void replace(long userId, String currentHash, String password, boolean requireChange) {
    PasswordRules.validate(password);
    var recent =
        jdbc.query(
            "SELECT password_hash FROM password_history WHERE user_id=? ORDER BY id DESC LIMIT 5",
            (row, index) -> row.getString(1),
            userId);
    if (encoder.matches(password, currentHash)
        || recent.stream().anyMatch(hash -> encoder.matches(password, hash))) {
      throw new ApiException(400, "不能重复使用最近五次密码");
    }
    String encoded = encoder.encode(password);
    if (recent.isEmpty()) {
      jdbc.update(
          "INSERT INTO password_history(user_id,password_hash) VALUES (?,?)", userId, currentHash);
    }
    jdbc.update(
        "UPDATE app_user SET password_hash=?,must_change_password=?,auth_version=auth_version+1"
            + " WHERE id=?",
        encoded,
        requireChange,
        userId);
    jdbc.update(
        "INSERT INTO password_history(user_id,password_hash) VALUES (?,?)", userId, encoded);
  }
}
