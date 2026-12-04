package com.safostudio.payment.refund.service;

import com.safostudio.payment.refund.domain.RefundCapacity;
import com.safostudio.payment.refund.domain.RefundRequestCommand;
import com.safostudio.payment.refund.domain.RefundRequestFingerprint;
import com.safostudio.payment.refund.repository.RefundRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.exception.ErrorCode;
import com.safostudio.payment.shared.security.DataScope;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/** Scoped request/cancel/read; provider dispatch requires a separate approved SERVICE workflow. */
@Service
@RequiredArgsConstructor
public class RefundCommands {
  private final RefundRepository repository;
  private final ExecutionTransactions transactions;

  public UUID request(RefundRequestCommand command) {
    var scope = DataScope.tenant();
    var context = ExecutionContexts.require();
    var hash = RefundRequestFingerprint.compute(scope.id(), scope.environment(), command);
    try {
      return transactions.write(context, () -> repository.request(command, hash));
    } catch (DuplicateKeyException conflict) {
      throw new BusinessException(
          ErrorCode.CONFLICT, "Refund request conflicts with an earlier command");
    }
  }

  public boolean cancelRequest(UUID refundId) {
    return transactions.write(ExecutionContexts.require(), () -> repository.cancel(refundId));
  }

  public Optional<RefundCapacity> capacity(UUID paymentId) {
    return transactions.read(ExecutionContexts.require(), () -> repository.capacity(paymentId));
  }

  public List<RefundRepository.Refund> forPayment(UUID paymentId) {
    return transactions.read(ExecutionContexts.require(), () -> repository.forPayment(paymentId));
  }

  public Optional<RefundRepository.Refund> find(UUID refundId) {
    return transactions.read(ExecutionContexts.require(), () -> repository.find(refundId));
  }
}
