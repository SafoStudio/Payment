package com.safostudio.payment.organization.domain;

import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.util.LinkedHashSet;
import java.util.Set;

public enum OrganizationRole {
  OWNER,
  ADMIN,
  FINANCE,
  DEVELOPER,
  VIEWER;

  private static final Set<String> READ =
      Set.of(
          "org:payment:read",
          "org:refund:read",
          "org:ledger:read",
          "org:fee:read",
          "org:payout:read");
  private static final Set<String> OPERATIONS =
      Set.of(
          "org:refund:request",
          "org:refund:approve",
          "org:payout:request",
          "org:payout:approve",
          "org:payout:cancel",
          "org:payout_destination:read",
          "org:audit:read",
          "org:reconciliation:read",
          "org:export:create");
  private static final Set<String> INTEGRATION =
      Set.of(
          "org:provider_connection:request",
          "org:routing:write",
          "org:api_key:read",
          "org:api_key:write",
          "org:webhook:read",
          "org:webhook:write",
          "org:payment:create",
          "org:payment:cancel",
          "org:automation:configure");

  public Set<String> permissions(Environment environment) {
    Set<String> result =
        new LinkedHashSet<>(Set.of("org:organization:read", "org:notification:read"));
    if (this != DEVELOPER || environment == Environment.SANDBOX) result.addAll(READ);
    if (this == OWNER
        || this == ADMIN
        || this == FINANCE
        || this == DEVELOPER && environment == Environment.SANDBOX) {
      result.addAll(OPERATIONS);
      result.addAll(Set.of("org:automation:read", "org:automation:run"));
    }
    if (this == OWNER || this == ADMIN || this == DEVELOPER)
      result.addAll(Set.of("org:provider_connection:read", "org:routing:read"));
    if (this == OWNER || this == ADMIN || this == DEVELOPER && environment == Environment.SANDBOX)
      result.addAll(INTEGRATION);
    if (this == OWNER || this == ADMIN)
      result.addAll(
          Set.of(
              "org:organization:update",
              "org:member:read",
              "org:member:invite",
              "org:member:manage",
              "org:support_access:read"));
    if (this == OWNER)
      result.addAll(
          Set.of(
              "org:organization:close",
              "org:ownership:transfer",
              "org:support_access:grant",
              "org:payout_destination:request_change"));
    return Set.copyOf(result);
  }
}
