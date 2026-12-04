package com.safostudio.payment.payment.repository;

import com.safostudio.payment.payment.domain.PaymentCommand;
import com.safostudio.payment.payment.domain.PaymentExecutionPlan;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.DataScope;
import com.safostudio.payment.worker.domain.WorkerLease;
import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class PaymentExecutionRepository {
  private static final ObjectMapper JSON = new ObjectMapper();
  private final JdbcTemplate jdbc;

  public record Status(
      UUID operationId,
      UUID paymentId,
      String state,
      String accountingStatus,
      boolean reviewRequired,
      boolean fundingConfirmed) {}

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
                    r.getBoolean("funding_confirmed")),
            scope.id(),
            scope.environment().name(),
            paymentId)
        .stream()
        .findFirst();
  }

  public PaymentExecutionPlan prepare(WorkerLease lease) {
    DataScope.platform();
    var node =
        JSON.readTree(
            jdbc.queryForObject(
                "SELECT payment_prepare(?,?,?)::text",
                String.class,
                lease.taskId(),
                lease.token(),
                lease.fence()));
    return new PaymentExecutionPlan(
        PaymentExecutionPlan.Action.valueOf(node.get("action").asString()),
        UUID.fromString(node.get("operationId").asString()),
        UUID.fromString(node.get("paymentId").asString()),
        UUID.fromString(node.get("attemptId").asString()),
        UUID.fromString(node.get("providerOperationId").asString()),
        UUID.fromString(node.get("accountId").asString()),
        node.get("adapter").asString(),
        node.get("attemptVersion").asLong(),
        node.get("reference").isNull() ? null : node.get("reference").asString(),
        Money.parse(node.get("amount").asString(), node.get("currency").asString()),
        node.get("method").asString(),
        node.get("httpTimeoutMs").asInt());
  }

  public boolean record(WorkerLease lease, PaymentExecutionPlan plan, ProviderResult result) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT payment_record_result(?,?,?,?,?,?,?)",
            Boolean.class,
            lease.taskId(),
            lease.token(),
            lease.fence(),
            plan.attemptVersion(),
            result.outcome().name(),
            result.providerReference(),
            result.code()));
  }

  public UUID postCapture(WorkerLease lease) {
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
