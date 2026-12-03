package com.safostudio.payment.ledger.posting.service;

import com.safostudio.payment.ledger.posting.repository.JournalRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

/** Internal evidence-driven posting only; no public financial endpoint or scheduled processor. */
@Service
@RequiredArgsConstructor
public class JournalPostingService {
  private final JournalRepository repository;
  private final ExecutionTransactions transactions;

  public UUID capture(UUID evidenceEvent) {
    if (evidenceEvent == null) throw BusinessException.validationError("Evidence event required");
    return post(() -> repository.capture(evidenceEvent));
  }

  public UUID funding(UUID evidenceEvent, Money providerFee, Money platformFee) {
    if (evidenceEvent == null
        || providerFee == null
        || platformFee == null
        || !providerFee.currency().equals(platformFee.currency()))
      throw BusinessException.validationError(
          "Funding evidence and matching fee currencies required");
    return post(() -> repository.funding(evidenceEvent, providerFee, platformFee));
  }

  private <T> T post(Supplier<T> action) {
    var context = ExecutionContexts.require();
    if (context.scope() != ExecutionContext.Scope.PLATFORM
        || context.actor() != ExecutionContext.Actor.SERVICE
        || context.platformEntityId() == null
        || !context.permissions().contains("platform:ledger:post"))
      throw new AccessDeniedException("Scoped ledger service grant required");
    // SQL rechecks the persisted grant/version/expiry under the same transaction context.
    return transactions.write(context, action);
  }
}
