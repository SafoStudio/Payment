package com.safostudio.payment.worker.repository;

import com.safostudio.payment.shared.security.DataScope;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.worker.domain.WorkerLease;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class WorkerTaskRepository {
  private final JdbcTemplate jdbc;

  public record Task(
      UUID id,
      String kind,
      String type,
      int schemaVersion,
      UUID aggregateId,
      UUID eventId,
      String payload,
      String currentStep,
      String state) {}

  public UUID enqueue(
      String kind,
      String type,
      UUID aggregate,
      UUID event,
      UUID grant,
      UUID service,
      int schemaVersion,
      String payload) {
    var s = DataScope.current();
    var c = ExecutionContexts.require();
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO worker_tasks(id,scope_kind,scope_id,organization_id,platform_entity_id,environment,task_kind,task_type,aggregate_id,event_id,service_grant_id,service_id,schema_version,payload,correlation_id,causation_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?,?)",
        id,
        s.kind().name(),
        s.id(),
        c.organizationId(),
        c.platformEntityId(),
        s.environment().name(),
        kind,
        type,
        aggregate,
        event,
        grant,
        service,
        schemaVersion,
        payload,
        c.correlationId(),
        c.causationId());
    return id;
  }

  public Optional<Task> load(WorkerLease lease) {
    requireLease(lease);
    return jdbc
        .query(
            "SELECT * FROM worker_tasks WHERE scope_kind=? AND scope_id=? AND environment=? AND id=? AND status='LEASED' AND lease_token=? AND fence=? AND lease_until>clock_timestamp()",
            (r, n) ->
                new Task(
                    r.getObject("id", UUID.class),
                    r.getString("task_kind"),
                    r.getString("task_type"),
                    r.getInt("schema_version"),
                    r.getObject("aggregate_id", UUID.class),
                    r.getObject("event_id", UUID.class),
                    r.getString("payload"),
                    r.getString("current_step"),
                    r.getString("state")),
            lease.scope().kind().name(),
            lease.scope().id(),
            lease.scope().environment().name(),
            lease.taskId(),
            lease.token(),
            lease.fence())
        .stream()
        .findFirst();
  }

  /** Call before local business writes, in the same short transaction; holds the lease row lock. */
  public boolean lock(WorkerLease lease) {
    requireLease(lease);
    return !jdbc.query(
            "SELECT id FROM worker_tasks WHERE scope_kind=? AND scope_id=? AND environment=? AND id=? AND status='LEASED' AND lease_token=? AND fence=? AND lease_until>clock_timestamp() FOR UPDATE",
            (r, n) -> r.getObject(1, UUID.class),
            lease.scope().kind().name(),
            lease.scope().id(),
            lease.scope().environment().name(),
            lease.taskId(),
            lease.token(),
            lease.fence())
        .isEmpty();
  }

  public boolean complete(WorkerLease lease) {
    requireLease(lease);
    return jdbc.update(
            "UPDATE worker_tasks SET status='DONE',lease_token=NULL,lease_until=NULL WHERE scope_kind=? AND scope_id=? AND environment=? AND id=? AND service_grant_id=? AND service_id=? AND status='LEASED' AND lease_token=? AND fence=? AND lease_until>clock_timestamp()",
            lease.scope().kind().name(),
            lease.scope().id(),
            lease.scope().environment().name(),
            lease.taskId(),
            lease.serviceGrantId(),
            lease.serviceId(),
            lease.token(),
            lease.fence())
        == 1;
  }

  public boolean retry(
      WorkerLease lease, java.time.Instant nextAttempt, int maxAttempts, String errorCode) {
    requireLease(lease);
    if (maxAttempts < 1
        || maxAttempts > 100
        || !nextAttempt.isAfter(java.time.Instant.now())
        || errorCode == null
        || !errorCode.matches("[A-Z0-9_]{1,80}"))
      throw new IllegalArgumentException("Invalid retry policy");
    return jdbc.update(
            "UPDATE worker_tasks SET status=CASE WHEN attempts>=? THEN 'DEAD' ELSE 'PENDING' END,next_attempt_at=?,last_error_code=?,lease_token=NULL,lease_until=NULL WHERE scope_kind=? AND scope_id=? AND environment=? AND id=? AND service_grant_id=? AND service_id=? AND status='LEASED' AND lease_token=? AND fence=? AND lease_until>clock_timestamp()",
            maxAttempts,
            java.sql.Timestamp.from(nextAttempt),
            errorCode,
            lease.scope().kind().name(),
            lease.scope().id(),
            lease.scope().environment().name(),
            lease.taskId(),
            lease.serviceGrantId(),
            lease.serviceId(),
            lease.token(),
            lease.fence())
        == 1;
  }

  public boolean checkpoint(
      WorkerLease lease, String step, String state, java.time.Instant nextAttempt) {
    requireLease(lease);
    if (step == null || !step.matches("[A-Z0-9_]{1,80}"))
      throw new IllegalArgumentException("Invalid step");
    return jdbc.update(
            "UPDATE worker_tasks SET current_step=?,state=?::jsonb,status='PENDING',next_attempt_at=?,last_error_code=NULL,lease_token=NULL,lease_until=NULL WHERE scope_kind=? AND scope_id=? AND environment=? AND id=? AND service_grant_id=? AND service_id=? AND status='LEASED' AND lease_token=? AND fence=? AND lease_until>clock_timestamp()",
            step,
            state,
            java.sql.Timestamp.from(nextAttempt),
            lease.scope().kind().name(),
            lease.scope().id(),
            lease.scope().environment().name(),
            lease.taskId(),
            lease.serviceGrantId(),
            lease.serviceId(),
            lease.token(),
            lease.fence())
        == 1;
  }

  private void requireLease(WorkerLease lease) {
    lease.scope().requireCurrent();
    var c = ExecutionContexts.require();
    if (c.actor() != ExecutionContext.Actor.SERVICE
        || !c.actorId().equals(lease.serviceId())
        || !java.util.Objects.equals(c.serviceGrantId(), lease.serviceGrantId())
        || c.authorizationVersion() != lease.grantVersion())
      throw new AccessDeniedException("Worker grant mismatch");
  }
}
