package com.safostudio.payment.provider.service;

import com.safostudio.payment.provider.domain.ProviderEvent;
import com.safostudio.payment.provider.repository.ProviderInboxRepository;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Internal storage boundary. No public endpoint or automatic financial processing. */
@Service
@RequiredArgsConstructor
public class ProviderInbox {
  private final ExecutionTransactions transactions;
  private final ProviderInboxRepository repository;

  /**
   * Only call after provider-specific verification of original bytes, replay rules and trusted
   * account mapping. The service grant authorizes storage; it does not authenticate a PSP delivery.
   * A return value means the intake transaction committed, so the transport may acknowledge the
   * delivery.
   */
  public UUID persistVerified(UUID trustedAccount, ProviderEvent event, String payloadHash) {
    var context = ExecutionContexts.require();
    if (context.scope() != ExecutionContext.Scope.PLATFORM
        || context.actor() != ExecutionContext.Actor.SERVICE
        || !context.permissions().contains(Permissions.Platform.PROVIDER_EVENT_INGEST))
      throw new AccessDeniedException("Explicit provider event intake service required");
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Intake must commit before acknowledging delivery");
    Objects.requireNonNull(trustedAccount);
    Objects.requireNonNull(event);
    if (payloadHash == null || !payloadHash.matches("[0-9a-f]{64}"))
      throw new IllegalArgumentException("Original payload SHA-256 required");
    return transactions.write(
        context, () -> repository.receive(trustedAccount, event, payloadHash));
  }
}
