package com.safostudio.payment.provider.service;

import com.safostudio.payment.provider.repository.ProviderInboxRepository;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Explicit local routing only. No scheduler; a routed receipt is not financial settlement. */
@Service
@RequiredArgsConstructor
public class ProviderInboxProcessor {
  private final ExecutionTransactions transactions;
  private final ProviderInboxRepository repository;

  public String route(UUID receipt) {
    var context = requireService();
    Objects.requireNonNull(receipt);
    return transactions.write(context, () -> repository.route(receipt));
  }

  /** Routes one due receipt atomically. Contending processors skip locked receipts and tasks. */
  public Optional<UUID> routeNext() {
    return transactions.write(requireService(), repository::routeNext);
  }

  private ExecutionContext requireService() {
    var context = ExecutionContexts.require();
    if (context.scope() != ExecutionContext.Scope.PLATFORM
        || context.actor() != ExecutionContext.Actor.SERVICE
        || !context.permissions().contains(Permissions.Platform.PROVIDER_EVENT_PROCESS))
      throw new AccessDeniedException("Explicit provider event processing service required");
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Inbox routing requires its own short transaction");
    return context;
  }
}
