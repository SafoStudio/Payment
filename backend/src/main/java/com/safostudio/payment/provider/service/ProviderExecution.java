package com.safostudio.payment.provider.service;

import com.safostudio.payment.provider.adapter.ProviderAdapterRegistry;
import com.safostudio.payment.provider.adapter.ProviderRequest;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.Permissions;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Secret material stays inside the provider module; network I/O follows the short secret read. */
@Service
@RequiredArgsConstructor
public class ProviderExecution {
  private final ProviderSecrets secrets;
  private final ProviderAdapterRegistry adapters;

  public ProviderResult execute(
      UUID account, String adapterKey, ProviderRequest request, boolean query) {
    var context = ExecutionContexts.require();
    if (context.scope() != ExecutionContext.Scope.PLATFORM
        || context.actor() != ExecutionContext.Actor.SERVICE
        || context.environment() != request.environment()
        || !context
            .permissions()
            .contains(
                request.operation() == ProviderRequest.Operation.REFUND
                    ? Permissions.Platform.REFUND_EXECUTE
                    : Permissions.Platform.PAYMENT_EXECUTE))
      throw new AccessDeniedException("Explicit platform payment service required");
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Provider execution must run outside a transaction");
    var adapter = adapters.get(adapterKey);
    if (!adapter.supports(
        request.environment(),
        query ? "STATUS" : request.operation().name(),
        request.method(),
        request.currency()))
      return new ProviderResult(
          ProviderResult.Outcome.CONFIGURATION_ERROR, null, "UNSUPPORTED_OPERATION");
    try (var material = secrets.executionSecrets(account, request.operation().name())) {
      var metadata = new java.util.HashMap<>(request.metadata());
      metadata.put("providerAccountId", account.toString());
      var authenticated =
          new ProviderRequest(
              request.environment(),
              request.paymentId(),
              request.operationId(),
              request.operation(),
              request.paymentReference(),
              request.operationReference(),
              request.amount(),
              request.currency(),
              request.method(),
              request.config(),
              metadata,
              material.credentials());
      if (query) return adapter.status(authenticated);
      return request.operation() == ProviderRequest.Operation.SALE
          ? adapter.initiate(authenticated)
          : adapter.refund(authenticated);
    }
  }
}
