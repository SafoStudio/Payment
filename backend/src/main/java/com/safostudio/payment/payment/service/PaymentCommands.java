package com.safostudio.payment.payment.service;

import com.safostudio.payment.ledger.idempotency.domain.PaymentRequestFingerprint;
import com.safostudio.payment.payment.domain.PaymentCommand;
import com.safostudio.payment.payment.repository.PaymentExecutionRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.exception.ErrorCode;
import com.safostudio.payment.shared.security.DataScope;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/** Internal coordinator only; deliberately not exposed by a controller or GraphQL mutation. */
@Service
@RequiredArgsConstructor
public class PaymentCommands {
  private final PaymentExecutionRepository repository;
  private final ExecutionTransactions transactions;

  public UUID create(PaymentCommand command, UUID provisionedWorkerGrant) {
    var context = ExecutionContexts.require();
    var scope = DataScope.tenant();
    var fingerprint =
        PaymentRequestFingerprint.compute(
            scope.id(),
            scope.environment(),
            command.bindingId(),
            command.amount(),
            command.method(),
            command.merchantReference());
    try {
      return transactions.write(
          context, () -> repository.submit(command, fingerprint, provisionedWorkerGrant));
    } catch (DuplicateKeyException conflict) {
      throw new BusinessException(
          ErrorCode.CONFLICT, "Payment command conflicts with an earlier request");
    }
  }

  public Optional<PaymentExecutionRepository.Status> status(UUID paymentId) {
    return transactions.read(ExecutionContexts.require(), () -> repository.status(paymentId));
  }
}
