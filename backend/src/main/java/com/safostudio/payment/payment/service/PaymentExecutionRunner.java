package com.safostudio.payment.payment.service;

import com.safostudio.payment.payment.domain.PaymentExecutionPlan;
import com.safostudio.payment.payment.repository.PaymentExecutionRepository;
import com.safostudio.payment.provider.adapter.ProviderRequest;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.service.ProviderExecution;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.worker.domain.WorkerLease;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Explicitly constructed internal runner. No bean, scheduled loop or automatic dispatch. */
public final class PaymentExecutionRunner {
  public enum Boundary {
    AFTER_PREPARE,
    AFTER_PROVIDER,
    AFTER_RESULT,
    AFTER_POSTING,
    BEFORE_ACK
  }

  private final PaymentExecutionRepository repository;
  private final ExecutionTransactions transactions;
  private final ProviderExecution provider;
  private final Consumer<Boundary> boundary;

  public PaymentExecutionRunner(
      PaymentExecutionRepository repository,
      ExecutionTransactions transactions,
      ProviderExecution provider) {
    this(repository, transactions, provider, ignored -> {});
  }

  /** Failure injection is local to the explicit runner instance; never a request parameter. */
  public PaymentExecutionRunner(
      PaymentExecutionRepository repository,
      ExecutionTransactions transactions,
      ProviderExecution provider,
      Consumer<Boundary> boundary) {
    this.repository = repository;
    this.transactions = transactions;
    this.provider = provider;
    this.boundary = boundary;
  }

  public void run(WorkerLease lease) {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Worker cannot inherit a business transaction");
    if (!"PAYMENT_EXECUTE".equals(lease.taskType()))
      throw new IllegalArgumentException("Wrong worker task");
    var context = lease.execution();
    var plan = transactions.write(context, () -> repository.prepare(lease));
    boundary.accept(Boundary.AFTER_PREPARE);
    switch (plan.action()) {
      case SUBMIT, QUERY -> {
        var result = call(context, lease, plan);
        boundary.accept(Boundary.AFTER_PROVIDER);
        if (!transactions.write(context, () -> repository.record(lease, plan, result)))
          throw new IllegalStateException("Stale provider result");
        boundary.accept(Boundary.AFTER_RESULT);
      }
      case ACCOUNTING -> {
        try {
          transactions.write(context, () -> repository.postCapture(lease));
        } catch (DataAccessException failure) {
          transactions.write(
              context,
              () -> {
                repository.postingFailed(lease);
                return null;
              });
          return;
        }
        boundary.accept(Boundary.AFTER_POSTING);
        acknowledge(context, lease);
      }
      case ACK -> acknowledge(context, lease);
      case WAIT -> {
        /* The persisted task has already been rescheduled without network I/O. */
      }
    }
  }

  private void acknowledge(ExecutionContext context, WorkerLease lease) {
    boundary.accept(Boundary.BEFORE_ACK);
    if (!transactions.write(context, () -> repository.acknowledge(lease)))
      throw new IllegalStateException("Payment is not ready for acknowledgement");
  }

  private ProviderResult call(
      ExecutionContext context, WorkerLease lease, PaymentExecutionPlan plan) {
    var request =
        new ProviderRequest(
            context.environment(),
            plan.paymentId(),
            plan.providerOperationId(),
            ProviderRequest.Operation.SALE,
            plan.reference(),
            plan.amount().amount(),
            plan.amount().currency(),
            plan.method(),
            null,
            Map.of(),
            Map.of());
    var executor = Executors.newVirtualThreadPerTaskExecutor();
    var future =
        executor.submit(
            () ->
                ExecutionContexts.call(
                    context,
                    () ->
                        provider.execute(
                            plan.accountId(),
                            plan.adapter(),
                            request,
                            plan.action() == PaymentExecutionPlan.Action.QUERY)));
    long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(plan.httpTimeoutMs());
    try {
      while (true) {
        long remaining = end - System.nanoTime();
        if (remaining <= 0) return ProviderResult.unknown("PROVIDER_HTTP_TIMEOUT");
        try {
          var result =
              future.get(Math.min(remaining, TimeUnit.SECONDS.toNanos(5)), TimeUnit.NANOSECONDS);
          return result == null ? ProviderResult.unknown("EMPTY_PROVIDER_RESULT") : result;
        } catch (TimeoutException waiting) {
          if (System.nanoTime() >= end) return ProviderResult.unknown("PROVIDER_HTTP_TIMEOUT");
          transactions.write(
              context,
              () -> {
                repository.heartbeat(lease);
                return null;
              });
        }
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return ProviderResult.unknown("PROVIDER_INTERRUPTED");
    } catch (ExecutionException failure) {
      // No raw provider/transport exception text is persisted or treated as a definitive decline.
      return ProviderResult.unknown("PROVIDER_CALL_FAILED");
    } finally {
      future.cancel(true);
      executor.shutdownNow();
    }
  }
}
