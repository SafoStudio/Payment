package com.safostudio.payment.user.domain;

import java.util.Set;

public enum PlatformRole {
  PLATFORM_ADMIN(Set.of("platform:user:read", "platform:user:manage", "platform:catalog:manage")),
  PLATFORM_SUPPORT(Set.of("platform:case:read")),
  PLATFORM_FINANCE(Set.of("platform:treasury:read", "platform:reconciliation:read")),
  PLATFORM_RISK(Set.of("platform:risk:read", "platform:verification:review"));

  private final Set<String> permissions;

  PlatformRole(Set<String> permissions) {
    this.permissions = permissions;
  }

  public Set<String> permissions() {
    return permissions;
  }
}
