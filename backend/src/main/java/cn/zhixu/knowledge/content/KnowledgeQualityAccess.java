package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import org.springframework.stereotype.Component;

@Component
class KnowledgeQualityAccess {
  private final AccountService accounts;
  private final ContentRepository content;

  KnowledgeQualityAccess(AccountService accounts, ContentRepository content) {
    this.accounts = accounts;
    this.content = content;
  }

  long check(String actor, long library, boolean manage) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    content.role(library, account.id());
    if (manage && !content.canManage(library, account.id())) throw ApiException.hidden();
    return account.id();
  }

  long lock(String actor, long library, boolean manage, boolean write) {
    check(actor, library, manage);
    content.lock(library);
    long user = check(actor, library, manage);
    if (write) content.requireWritable(library);
    return user;
  }

  static String text(String value, int maximum, boolean required, String label) {
    if (value == null) value = "";
    String clean = value.strip();
    if (clean.length() > maximum || (required && clean.isEmpty()) || clean.indexOf('\0') >= 0)
      throw new ApiException(400, label + "需填写有效文本，最多" + maximum + "字");
    return clean;
  }
}
