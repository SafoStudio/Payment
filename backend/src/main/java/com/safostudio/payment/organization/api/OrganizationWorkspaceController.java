package com.safostudio.payment.organization.api;

import com.safostudio.payment.fee.service.TenantFeeQuery;
import com.safostudio.payment.ledger.account.service.TenantAccountQuery;
import com.safostudio.payment.ledger.audit.service.TenantAuditQuery;
import com.safostudio.payment.notification.repository.NotificationRepository;
import com.safostudio.payment.notification.service.TenantNotificationQuery;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.ContextValue;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

/** Tenant metadata views; no money execution, posting or pooled balances. */
@Controller
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class OrganizationWorkspaceController {
  private final TenantAccountQuery accounts;
  private final TenantFeeQuery fees;
  private final TenantAuditQuery audit;
  private final TenantNotificationQuery notifications;

  @QueryMapping
  public List<TenantAccountQuery.Account> organizationAccounts(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, accounts::accounts);
  }

  @QueryMapping
  public List<TenantAccountQuery.Balance> organizationBalances(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, accounts::balanceView);
  }

  @QueryMapping
  public TenantAccountQuery.Statement organizationStatement(
      @Argument String currency,
      @Argument String after,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> accounts.statement(currency, after));
  }

  @QueryMapping
  public List<TenantFeeQuery.Agreement> organizationFeeAgreements(
      @Argument String currency, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> fees.agreements(currency));
  }

  @QueryMapping
  public TenantAuditQuery.Page organizationAudit(
      @Argument String after, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> audit.page(after));
  }

  @QueryMapping
  public TenantNotificationQuery.Page organizationNotifications(
      @Argument String after, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> notifications.page(after));
  }

  @MutationMapping
  public NotificationRepository.ReadResult markOrganizationNotificationRead(
      @Argument UUID id, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> notifications.markRead(id));
  }
}
