package com.safostudio.payment.refund.service;

import com.safostudio.payment.refund.repository.RefundExecutionRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.exception.ErrorCode;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

/** Explicit internal scheduling/recovery only, after an independent approved refund request. */
@Service
@RequiredArgsConstructor
public class RefundExecutionService {
  private final RefundExecutionRepository repository;
  private final ExecutionTransactions transactions;

  public UUID execute(UUID refund, Instant businessDeadline, int httpTimeoutMs) {
    var context = requireService();
    if (refund == null || businessDeadline == null || httpTimeoutMs < 100 || httpTimeoutMs > 120000)
      throw BusinessException.validationError("Invalid refund execution policy");
    try {
      return transactions.write(
          context, () -> repository.execute(refund, businessDeadline, httpTimeoutMs));
    } catch (DuplicateKeyException conflict) {
      throw new BusinessException(
          ErrorCode.CONFLICT, "Refund execution conflicts with its stored policy");
    }
  }

  public boolean resume(UUID operation) {
    return transactions.write(requireService(), () -> repository.resume(operation));
  }

  private ExecutionContext requireService() {
    var context = ExecutionContexts.require();
    if (context.scope() != ExecutionContext.Scope.PLATFORM
        || context.actor() != ExecutionContext.Actor.SERVICE
        || context.platformEntityId() == null
        || !context.permissions().contains(Permissions.Platform.REFUND_EXECUTE))
      throw new AccessDeniedException("Explicit scoped refund execution grant required");
    return context;
  }
}
