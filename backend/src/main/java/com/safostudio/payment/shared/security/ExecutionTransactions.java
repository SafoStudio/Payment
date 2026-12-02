package com.safostudio.payment.shared.security;

import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Installs scope before opening a transaction; forbids changing scope in an existing transaction.
 */
@Component
public class ExecutionTransactions {
  private static final Object TRANSACTION_CONTEXT = new Object();
  private final PlatformTransactionManager manager;

  public ExecutionTransactions(PlatformTransactionManager manager) {
    this.manager = manager;
  }

  public <T> T read(ExecutionContext context, Supplier<T> action) {
    return execute(context, true, action);
  }

  public <T> T write(ExecutionContext context, Supplier<T> action) {
    return execute(context, false, action);
  }

  private <T> T execute(ExecutionContext context, boolean readOnly, Supplier<T> action) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      if (!context.equals(ExecutionContexts.current())
          || !context.equals(TransactionSynchronizationManager.getResource(TRANSACTION_CONTEXT)))
        throw new IllegalStateException("Cannot change execution scope inside a transaction");
      if (!readOnly && TransactionSynchronizationManager.isCurrentTransactionReadOnly())
        throw new IllegalStateException("Cannot write inside a read-only execution transaction");
    }
    return ExecutionContexts.call(
        context,
        () -> {
          var transaction = new TransactionTemplate(manager);
          transaction.setReadOnly(readOnly);
          return transaction.execute(
              status -> {
                if (!TransactionSynchronizationManager.hasResource(TRANSACTION_CONTEXT)) {
                  TransactionSynchronizationManager.bindResource(TRANSACTION_CONTEXT, context);
                  TransactionSynchronizationManager.registerSynchronization(
                      new TransactionSynchronization() {
                        @Override
                        public void afterCompletion(int completionStatus) {
                          TransactionSynchronizationManager.unbindResourceIfPossible(
                              TRANSACTION_CONTEXT);
                        }
                      });
                }
                return action.get();
              });
        });
  }
}
