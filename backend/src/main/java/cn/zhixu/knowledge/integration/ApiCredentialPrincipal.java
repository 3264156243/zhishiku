package cn.zhixu.knowledge.integration;

import java.security.Principal;

public record ApiCredentialPrincipal(String credentialId, String username, long version)
    implements Principal {
  @Override
  public String getName() {
    return username;
  }
}
