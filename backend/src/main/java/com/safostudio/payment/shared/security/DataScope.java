package com.safostudio.payment.shared.security;

import java.time.Instant;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;

/** Persistence partition derived only from the current execution, never from an input DTO. */
public record DataScope(
    ExecutionContext.Scope kind, UUID id, ExecutionContext.Environment environment) {
  public DataScope {
    if (kind == null
        || kind == ExecutionContext.Scope.IDENTITY
        || id == null
        || environment == null)
      throw new IllegalArgumentException(
          "A concrete organization/platform environment is required");
  }

  public static DataScope current() {
    var c = ExecutionContexts.require();
    return new DataScope(
        c.scope(),
        c.scope() == ExecutionContext.Scope.ORGANIZATION
            ? c.organizationId()
            : c.platformEntityId(),
        c.environment());
  }

  public static DataScope tenant() {
    var scope = current();
    if (scope.kind() != ExecutionContext.Scope.ORGANIZATION)
      throw new AccessDeniedException("Organization scope required");
    return scope;
  }

  public static DataScope platform() {
    var scope = current();
    if (scope.kind() != ExecutionContext.Scope.PLATFORM)
      throw new AccessDeniedException("Platform scope required");
    return scope;
  }

  public void requireCurrent() {
    if (!equals(current())) throw new AccessDeniedException("Scope mismatch");
  }

  /** A cursor cannot be reused across organizations, environments, or list resources. */
  public record Cursor(DataScope scope, String resource, Instant createdAt, UUID id) {
    public Cursor {
      if (scope == null || resource == null || createdAt == null || id == null)
        throw new IllegalArgumentException("Incomplete cursor");
    }

    public void require(String expected) {
      scope.requireCurrent();
      if (!resource.equals(expected)) throw new AccessDeniedException("Cursor resource mismatch");
    }
  }
}
