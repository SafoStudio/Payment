package com.safostudio.payment.organization.domain;

import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.Permissions;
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
          Permissions.Organization.PAYMENT_READ,
          Permissions.Organization.REFUND_READ,
          Permissions.Organization.LEDGER_READ,
          Permissions.Organization.FEE_READ,
          Permissions.Organization.PAYOUT_READ);
  private static final Set<String> OPERATIONS =
      Set.of(
          Permissions.Organization.REFUND_REQUEST,
          Permissions.Organization.REFUND_APPROVE,
          Permissions.Organization.PAYOUT_REQUEST,
          Permissions.Organization.PAYOUT_APPROVE,
          Permissions.Organization.PAYOUT_CANCEL,
          Permissions.Organization.PAYOUT_DESTINATION_READ,
          Permissions.Organization.AUDIT_READ,
          Permissions.Organization.RECONCILIATION_READ,
          Permissions.Organization.EXPORT_CREATE);
  private static final Set<String> INTEGRATION =
      Set.of(
          Permissions.Organization.PROVIDER_CONNECTION_REQUEST,
          Permissions.Organization.ROUTING_WRITE,
          Permissions.Organization.API_KEY_READ,
          Permissions.Organization.API_KEY_WRITE,
          Permissions.Organization.WEBHOOK_READ,
          Permissions.Organization.WEBHOOK_WRITE,
          Permissions.Organization.PAYMENT_CREATE,
          Permissions.Organization.PAYMENT_CANCEL,
          Permissions.Organization.AUTOMATION_CONFIGURE);

  public Set<String> permissions(Environment environment) {
    Set<String> result =
        new LinkedHashSet<>(
            Set.of(
                Permissions.Organization.ORGANIZATION_READ,
                Permissions.Organization.NOTIFICATION_READ));
    if (this != DEVELOPER || environment == Environment.SANDBOX) result.addAll(READ);
    if (this == OWNER
        || this == ADMIN
        || this == FINANCE
        || this == DEVELOPER && environment == Environment.SANDBOX) {
      result.addAll(OPERATIONS);
      result.addAll(
          Set.of(
              Permissions.Organization.AUTOMATION_READ, Permissions.Organization.AUTOMATION_RUN));
    }
    if (this == OWNER || this == ADMIN || this == DEVELOPER)
      result.addAll(
          Set.of(
              Permissions.Organization.PROVIDER_CONNECTION_READ,
              Permissions.Organization.ROUTING_READ));
    if (this == OWNER || this == ADMIN || this == DEVELOPER && environment == Environment.SANDBOX)
      result.addAll(INTEGRATION);
    if (this == OWNER || this == ADMIN)
      result.addAll(
          Set.of(
              Permissions.Organization.ORGANIZATION_UPDATE,
              Permissions.Organization.MEMBER_READ,
              Permissions.Organization.MEMBER_INVITE,
              Permissions.Organization.MEMBER_MANAGE,
              Permissions.Organization.SUPPORT_ACCESS_READ));
    if (this == OWNER)
      result.addAll(
          Set.of(
              Permissions.Organization.ORGANIZATION_CLOSE,
              Permissions.Organization.OWNERSHIP_TRANSFER,
              Permissions.Organization.SUPPORT_ACCESS_GRANT,
              Permissions.Organization.PAYOUT_DESTINATION_REQUEST_CHANGE));
    return Set.copyOf(result);
  }
}
