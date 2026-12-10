package com.safostudio.payment.refund.repository;

import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.shared.security.DataScope;
import com.safostudio.payment.worker.domain.ExecutionPlan;
import com.safostudio.payment.worker.domain.WorkerLease;
import com.safostudio.payment.worker.service.ExecutionStore;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class RefundExecutionRepository implements ExecutionStore {
  private final JdbcTemplate jdbc;

  public UUID execute(UUID refund, Instant deadline, int timeoutMs) {
    DataScope.platform();
    return jdbc.queryForObject(
        "SELECT refund_execute(?,?,?)", UUID.class, refund, Timestamp.from(deadline), timeoutMs);
  }

  @Override
  @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
  public String taskType() {
    return "REFUND_EXECUTE";
  }

  @Override
  public ExecutionPlan prepare(WorkerLease lease) {
    DataScope.platform();
    return ExecutionPlan.decode(
        jdbc.queryForObject(
            "SELECT refund_prepare(?,?,?)::text",
            String.class,
            lease.taskId(),
            lease.token(),
            lease.fence()));
  }

  @Override
  public boolean recordResult(
      WorkerLease lease, ExecutionPlan plan, ProviderResult result, long elapsedMillis) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT refund_record_result(?,?,?,?,?,?,?,?,?)",
            Boolean.class,
            lease.taskId(),
            lease.token(),
            lease.fence(),
            plan.attemptVersion(),
            result.outcome().name(),
            result.providerReference(),
            result.code(),
            plan.attemptId(),
            elapsedMillis));
  }

  @Override
  public UUID post(WorkerLease lease) {
    return jdbc.queryForObject(
        "SELECT refund_post(?,?,?)", UUID.class, lease.taskId(), lease.token(), lease.fence());
  }

  @Override
  public void postingFailed(WorkerLease lease) {
    jdbc.queryForObject(
        "SELECT refund_posting_failed(?,?,?)",
        Object.class,
        lease.taskId(),
        lease.token(),
        lease.fence());
  }

  @Override
  public boolean acknowledge(WorkerLease lease) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT refund_ack(?,?,?)",
            Boolean.class,
            lease.taskId(),
            lease.token(),
            lease.fence()));
  }

  @Override
  public void heartbeat(WorkerLease lease) {
    jdbc.queryForObject(
        "SELECT refund_heartbeat(?,?,?)",
        Object.class,
        lease.taskId(),
        lease.token(),
        lease.fence());
  }

  public boolean resume(UUID operation) {
    DataScope.platform();
    return Boolean.TRUE.equals(
        jdbc.queryForObject("SELECT refund_resume(?)", Boolean.class, operation));
  }
}
