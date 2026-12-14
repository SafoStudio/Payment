package com.safostudio.payment.worker.service;

import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.service.ProviderExecution;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.worker.domain.ExecutionPlan;
import com.safostudio.payment.worker.domain.WorkerLease;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Explicit construction only; no bean, scheduler or automatic financial dispatch. */
public final class ExecutionRunner {
  private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(ExecutionRunner.class);

  public enum Boundary {
    AFTER_PREPARE,
    AFTER_PROVIDER,
    AFTER_RESULT,
    AFTER_POSTING,
    BEFORE_ACK
  }

  private final ExecutionStore store;
  private final ExecutionTransactions transactions;
  private final ProviderExecution provider;
  private final Consumer<Boundary> boundary;

  public ExecutionRunner(
      ExecutionStore store, ExecutionTransactions transactions, ProviderExecution provider) {
    this(store, transactions, provider, ignored -> {});
  }

  public ExecutionRunner(
      ExecutionStore store,
      ExecutionTransactions transactions,
      ProviderExecution provider,
      Consumer<Boundary> boundary) {
    this.store = store;
    this.transactions = transactions;
    this.provider = provider;
    this.boundary = boundary;
  }

  public void run(WorkerLease lease) {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Worker cannot inherit a business transaction");
    if (!store.taskType().equals(lease.taskType()))
      throw new IllegalArgumentException("Wrong worker task");
    var context = lease.execution();
    var plan = transactions.write(context, () -> store.prepare(lease));
    boundary.accept(Boundary.AFTER_PREPARE);
    switch (plan.action()) {
      case SUBMIT, QUERY -> {
        heartbeat(context, lease);
        long started = System.nanoTime();
        var result = call(context, lease, plan);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        boundary.accept(Boundary.AFTER_PROVIDER);
        if (Boolean.FALSE.equals(
            transactions.write(
                context, () -> store.recordResult(lease, plan, result, elapsedMillis))))
          throw new IllegalStateException("Stale provider result");
        LOG.atInfo()
            .addKeyValue("correlationId", context.correlationId())
            .addKeyValue("operation", plan.action())
            .addKeyValue("outcome", result.outcome())
            .addKeyValue("durationMs", elapsedMillis)
            .log("Provider operation observation recorded");
        boundary.accept(Boundary.AFTER_RESULT);
      }
      case ACCOUNTING -> {
        try {
          transactions.write(context, () -> store.post(lease));
        } catch (TransientDataAccessException
            | RecoverableDataAccessException
            | DataAccessResourceFailureException unavailable) {
          // A fresh claim retries the same accounting step after the database recovers.
          throw unavailable;
        } catch (DataAccessException failure) {
          transactions.write(
              context,
              () -> {
                store.postingFailed(lease);
                return null;
              });
          return;
        }
        boundary.accept(Boundary.AFTER_POSTING);
        acknowledge(context, lease);
      }
      case ACK -> acknowledge(context, lease);
      case WAIT -> {
        /* The domain has persisted a safe reschedule. */
      }
    }
  }

  private void acknowledge(ExecutionContext context, WorkerLease lease) {
    boundary.accept(Boundary.BEFORE_ACK);
    if (Boolean.FALSE.equals(transactions.write(context, () -> store.acknowledge(lease))))
      throw new IllegalStateException("Operation is not ready for acknowledgement");
  }

  private ProviderResult call(ExecutionContext context, WorkerLease lease, ExecutionPlan plan) {
    var request = plan.request(context.environment());
    var future =
        new FutureTask<>(
            () ->
                ExecutionContexts.call(
                    context,
                    () ->
                        provider.execute(
                            plan.accountId(),
                            plan.adapter(),
                            request,
                            plan.action() == ExecutionPlan.Action.QUERY)));
    // Cancellation cannot force an adapter to stop. Persist UNKNOWN without joining its thread.
    long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(plan.httpTimeoutMs());
    Thread.startVirtualThread(future);
    return awaitProviderResult(future, end, context, lease);
  }

  /**
   * Cancels the provider future on every exit path and translates transport-level failures into
   * {@link ProviderResult#unknown(String)} outcomes. The deadline loop lives in {@link
   * #pollUntilDeadline}.
   */
  private ProviderResult awaitProviderResult(
      Future<ProviderResult> future, long end, ExecutionContext context, WorkerLease lease) {
    try {
      return pollUntilDeadline(future, end, context, lease);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return ProviderResult.unknown("PROVIDER_INTERRUPTED");
    } catch (ExecutionException failure) {
      return ProviderResult.unknown("PROVIDER_CALL_FAILED");
    } finally {
      future.cancel(true);
    }
  }

  /**
   * Polls the future in bounded slices, refreshing the lease heartbeat between slices, until the
   * deadline expires. Returns {@link ProviderResult#unknown(String)} on deadline or an empty
   * result.
   */
  private ProviderResult pollUntilDeadline(
      Future<ProviderResult> future, long end, ExecutionContext context, WorkerLease lease)
      throws InterruptedException, ExecutionException {
    while (true) {
      long remaining = end - System.nanoTime();
      if (remaining <= 0) return ProviderResult.unknown("PROVIDER_HTTP_TIMEOUT");
      try {
        var result = awaitProviderResultOnce(future, remaining);
        return result == null ? ProviderResult.unknown("EMPTY_PROVIDER_RESULT") : result;
      } catch (TimeoutException waiting) {
        if (System.nanoTime() >= end) return ProviderResult.unknown("PROVIDER_HTTP_TIMEOUT");
        heartbeat(context, lease);
      }
    }
  }

  private ProviderResult awaitProviderResultOnce(Future<ProviderResult> future, long remaining)
      throws InterruptedException, ExecutionException, TimeoutException {
    long waitNanos = Math.min(remaining, TimeUnit.SECONDS.toNanos(5));
    return future.get(waitNanos, TimeUnit.NANOSECONDS);
  }

  private void heartbeat(ExecutionContext context, WorkerLease lease) {
    transactions.write(
        context,
        () -> {
          store.heartbeat(lease);
          return null;
        });
  }
}
