package com.safostudio.payment.ledger.posting.service;

import com.safostudio.payment.ledger.posting.repository.LedgerContractRepository;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

/** Internal approval/accounting contracts; no dispatch endpoint, provider call or worker. */
@Service
@RequiredArgsConstructor
public class LedgerContractService {
  private final LedgerContractRepository repository;
  private final ExecutionTransactions transactions;

  public UUID prepare(UUID evidence) {
    return write(null, () -> repository.prepare(evidence));
  }

  public UUID approve(UUID approval, String hash) {
    var c = ExecutionContexts.require();
    if (c.scope() != ExecutionContext.Scope.PLATFORM
        || c.actor() != ExecutionContext.Actor.USER
        || !c.permissions().contains("platform:ledger:approve"))
      throw new AccessDeniedException("Independent finance approver required");
    return transactions.write(c, () -> repository.approve(approval, hash));
  }

  public UUID reserve(UUID approval) {
    return write("platform:ledger:post", () -> repository.reserve(approval));
  }

  public UUID settle(UUID evidence) {
    return write("platform:ledger:post", () -> repository.settle(evidence));
  }

  public UUID reverse(UUID approval) {
    return write("platform:ledger:repair", () -> repository.reverse(approval));
  }

  private <T> T write(String permission, Supplier<T> action) {
    var c = ExecutionContexts.require();
    if (c.scope() != ExecutionContext.Scope.PLATFORM
        || c.actor() != ExecutionContext.Actor.SERVICE
        || c.platformEntityId() == null
        || (permission != null && !c.permissions().contains(permission)))
      throw new AccessDeniedException("Scoped ledger service required");
    return transactions.write(c, action);
  }
}
