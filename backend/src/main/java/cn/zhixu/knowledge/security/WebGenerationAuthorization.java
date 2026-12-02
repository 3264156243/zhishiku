package cn.zhixu.knowledge.security;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.identity.AccountService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.util.Objects;

/** Captures the original web session; a later login cannot revive this generation. */
public final class WebGenerationAuthorization {
  public static final String ATTRIBUTE = WebGenerationAuthorization.class.getName();
  private final HttpServletRequest request;
  private final HttpSession session;
  private final String sessionId;
  private final String actor;
  private final long version;
  private final AccountService accounts;
  private final Clock clock;

  public WebGenerationAuthorization(
      HttpServletRequest request, String actor, AccountService accounts, Clock clock) {
    this.request = request;
    this.actor = actor;
    this.accounts = accounts;
    this.clock = clock;
    this.session = request.getSession(false);
    if (session == null || !(session.getAttribute("accountVersion") instanceof Long value))
      throw expired();
    this.version = value;
    this.sessionId = session.getId();
    verify();
    request.setAttribute(ATTRIBUTE, this);
  }

  public void verify() {
    try {
      if (!sessionId.equals(session.getId())
          || !Objects.equals(session.getAttribute("accountVersion"), version)) throw expired();
      var name = session.getAttribute("accountName");
      if (name != null && !name.equals(actor)) throw expired();
      int idle = session.getMaxInactiveInterval();
      if (idle > 0
          && clock.instant().toEpochMilli() - session.getLastAccessedTime() >= idle * 1000L) {
        session.invalidate();
        throw expired();
      }
    } catch (IllegalStateException invalidated) {
      throw expired();
    }
    var account = accounts.require(actor);
    if (account.authVersion() != version || account.mustChangePassword()) throw expired();
  }

  public void clear() {
    request.removeAttribute(ATTRIBUTE);
  }

  private ApiException expired() {
    return new ApiException(401, "身份已失效，请重新登录后重新提问");
  }
}
