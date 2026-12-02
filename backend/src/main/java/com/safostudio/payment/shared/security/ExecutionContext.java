package com.safostudio.payment.shared.security;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** Server-created authorization snapshot; identifiers supplied by a client are not grants. */
public record ExecutionContext(
    Scope scope,
    Actor actor,
    UUID actorId,
    UUID organizationId,
    UUID platformEntityId,
    Environment environment,
    Set<String> permissions,
    long authorizationVersion,
    String correlationId,
    String causationId,
    UUID serviceGrantId,
    UUID automationRunId,
    UUID initiatedBy,
    Instant authenticatedAt) {
  public enum Scope {
    IDENTITY,
    ORGANIZATION,
    PLATFORM
  }

  public enum Actor {
    USER,
    API_KEY,
    SERVICE
  }

  public enum Environment {
    SANDBOX,
    LIVE
  }

  public ExecutionContext {
    permissions = Set.copyOf(permissions);
    if (scope == Scope.ORGANIZATION && organizationId == null)
      throw new IllegalArgumentException("Organization scope requires an organization");
    if (scope != Scope.ORGANIZATION && organizationId != null)
      throw new IllegalArgumentException("Organization outside organization scope");
    if (actor == null || actorId == null || scope == null)
      throw new IllegalArgumentException("Actor and scope are required");
  }
}
