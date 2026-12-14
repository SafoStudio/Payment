package com.safostudio.payment.worker.domain;

import com.safostudio.payment.shared.security.DataScope;
import com.safostudio.payment.shared.security.ExecutionContext;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.NonNull;

/** A persisted claim, not an HTTP principal or a grant to read arbitrary tenants. */
public record WorkerLease(
    UUID taskId,
    DataScope scope,
    String taskKind,
    String taskType,
    UUID aggregateId,
    UUID serviceGrantId,
    UUID serviceId,
    long grantVersion,
    Set<String> permissions,
    String correlationId,
    String causationId,
    UUID token,
    Instant until,
    long fence) {
  public WorkerLease {
    permissions = Set.copyOf(permissions);
    if (taskId == null
        || scope == null
        || serviceGrantId == null
        || serviceId == null
        || token == null
        || until == null
        || fence < 1) throw new IllegalArgumentException("Incomplete worker claim");
  }

  @Override
  public @NonNull String toString() {
    return "WorkerLease[taskId=" + taskId + ", fence=" + fence + "]";
  }

  /** DB policies recheck this grant's version, revocation and expiry on every statement. */
  public ExecutionContext execution() {
    if (!until.isAfter(Instant.now()))
      throw new org.springframework.security.access.AccessDeniedException("Worker lease expired");
    return new ExecutionContext(
        scope.kind(),
        ExecutionContext.Actor.SERVICE,
        serviceId,
        null,
        0,
        scope.kind() == ExecutionContext.Scope.ORGANIZATION ? scope.id() : null,
        scope.kind() == ExecutionContext.Scope.PLATFORM ? scope.id() : null,
        scope.environment(),
        permissions,
        grantVersion,
        correlationId,
        causationId,
        serviceGrantId,
        null,
        null,
        Instant.now());
  }
}
