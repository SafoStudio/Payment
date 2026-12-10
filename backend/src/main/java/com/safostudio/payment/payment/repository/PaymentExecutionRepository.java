package com.safostudio.payment.payment.repository;

import com.safostudio.payment.payment.domain.PaymentCommand;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.shared.security.DataScope;
import com.safostudio.payment.worker.domain.ExecutionPlan;
import com.safostudio.payment.worker.domain.WorkerLease;
import com.safostudio.payment.worker.service.ExecutionStore;
import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class PaymentExecutionRepository implements ExecutionStore {
  private final JdbcTemplate jdbc;

  public record Status(
      UUID operationId,
      UUID paymentId,
      String state,
      String accountingStatus,
      boolean reviewRequired,
      boolean fundingConfirmed,
      String customerActionUrl) {}

  public UUID submit(PaymentCommand command, String fingerprint, UUID workerGrant) {
    DataScope.tenant();
    return jdbc.queryForObject(
        "SELECT payment_submit(?,?,?,?,?,?,?,?,?,?)",
        UUID.class,
        command.bindingId(),
        command.amount().amount(),
        command.amount().currency(),
        command.method(),
        command.merchantReference(),
        command.idempotencyKey(),
        fingerprint,
        Timestamp.from(command.businessDeadline()),
        command.httpTimeoutMs(),
        workerGrant);
  }

  public Optional<Status> status(UUID paymentId) {
    var scope = DataScope.tenant();
    return jdbc
        .query(
            "SELECT * FROM payment_execution_facts WHERE organization_id=? AND environment=? AND payment_id=?",
            (r, n) ->
                new Status(
                    r.getObject("operation_id", UUID.class),
                    r.getObject("payment_id", UUID.class),
                    r.getString("state"),
                    r.getString("accounting_status"),
                    r.getBoolean("review_required"),
                    r.getBoolean("funding_confirmed"),
                    r.getString("customer_action_url")),
            scope.id(),
            scope.environment().name(),
            paymentId)
        .stream()
        .findFirst();
  }

  @Override
  @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
  public String taskType() {
    return "PAYMENT_EXECUTE";
  }

  public ExecutionPlan prepare(WorkerLease lease) {
    DataScope.platform();
    return ExecutionPlan.decode(
        jdbc.queryForObject(
            "SELECT payment_prepare(?,?,?)::text",
            String.class,
            lease.taskId(),
            lease.token(),
            lease.fence()));
  }

  public boolean recordResult(
      WorkerLease lease, ExecutionPlan plan, ProviderResult result, long elapsedMillis) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT payment_record_result(?,?,?,?,?,?,?,?,?,?)",
            Boolean.class,
            lease.taskId(),
            lease.token(),
            lease.fence(),
            plan.attemptVersion(),
            result.outcome().name(),
            result.providerReference(),
            result.code(),
            result.customerActionUrl(),
            plan.attemptId(),
            elapsedMillis));
  }

  public UUID post(WorkerLease lease) {
    return jdbc.queryForObject(
        "SELECT payment_post_capture(?,?,?)",
        UUID.class,
        lease.taskId(),
        lease.token(),
        lease.fence());
  }

  public void postingFailed(WorkerLease lease) {
    jdbc.queryForObject(
        "SELECT payment_posting_failed(?,?,?)",
        Object.class,
        lease.taskId(),
        lease.token(),
        lease.fence());
  }

  public boolean acknowledge(WorkerLease lease) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT payment_ack(?,?,?)",
            Boolean.class,
            lease.taskId(),
            lease.token(),
            lease.fence()));
  }

  public void heartbeat(WorkerLease lease) {
    jdbc.queryForObject(
        "SELECT payment_heartbeat(?,?,?)",
        Object.class,
        lease.taskId(),
        lease.token(),
        lease.fence());
  }

  public boolean resume(UUID operationId) {
    DataScope.platform();
    return Boolean.TRUE.equals(
        jdbc.queryForObject("SELECT payment_resume(?)", Boolean.class, operationId));
  }
}
