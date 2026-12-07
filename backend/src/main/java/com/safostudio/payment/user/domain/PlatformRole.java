package com.safostudio.payment.user.domain;

import com.safostudio.payment.shared.security.Permissions;
import java.util.Set;

public enum PlatformRole {
  PLATFORM_ADMIN(
      Set.of(
          Permissions.Platform.USER_READ,
          Permissions.Platform.USER_MANAGE,
          Permissions.Platform.CATALOG_MANAGE,
          Permissions.Platform.PROVIDER_ACCOUNT_READ,
          Permissions.Platform.PROVIDER_ACCOUNT_MANAGE,
          Permissions.Platform.PROVIDER_SECRET_MANAGE)),
  PLATFORM_SUPPORT(Set.of(Permissions.Platform.CASE_READ)),
  PLATFORM_FINANCE(
      Set.of(
          Permissions.Platform.TREASURY_READ,
          Permissions.Platform.RECONCILIATION_READ,
          Permissions.Platform.LEDGER_APPROVE,
          Permissions.Platform.LEDGER_REPAIR_REQUEST,
          Permissions.Platform.PROVIDER_ACCOUNT_READ)),
  PLATFORM_RISK(
      Set.of(
          Permissions.Platform.RISK_READ,
          Permissions.Platform.VERIFICATION_REVIEW,
          Permissions.Platform.PROVIDER_ACCOUNT_READ));

  private final Set<String> permissions;

  PlatformRole(Set<String> permissions) {
    this.permissions = permissions;
  }

  public Set<String> permissions() {
    return permissions;
  }
}
