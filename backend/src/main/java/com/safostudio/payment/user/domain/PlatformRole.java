package com.safostudio.payment.user.domain;

import java.util.Set;

public enum PlatformRole {
  PLATFORM_ADMIN(
      Set.of(
          "platform:user:read",
          "platform:user:manage",
          "platform:catalog:manage",
          "platform:provider_account:read",
          "platform:provider_account:manage",
          "platform:provider_secret:manage")),
  PLATFORM_SUPPORT(Set.of("platform:case:read")),
  PLATFORM_FINANCE(
      Set.of(
          "platform:treasury:read",
          "platform:reconciliation:read",
          "platform:ledger:approve",
          "platform:ledger:repair:request",
          "platform:provider_account:read")),
  PLATFORM_RISK(
      Set.of(
          "platform:risk:read", "platform:verification:review", "platform:provider_account:read"));

  private final Set<String> permissions;

  PlatformRole(Set<String> permissions) {
    this.permissions = permissions;
  }

  public Set<String> permissions() {
    return permissions;
  }
}
