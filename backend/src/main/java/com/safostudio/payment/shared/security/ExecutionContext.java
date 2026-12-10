package com.safostudio.payment.shared.security;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** Server-created authorization snapshot; identifiers supplied by a client are not grants. */
public record ExecutionContext(
    Scope scope,
    Actor actor,
    UUID actorId,
    String actorEmail,
    long authenticationVersion,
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
    Instant authenticatedAt,
    AutomationSource automationSource) {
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

  public enum AutomationSource {
    SYSTEM_RULE,
    AI
  }

  public ExecutionContext(
      Scope scope,
      Actor actor,
      UUID actorId,
      String actorEmail,
      long authenticationVersion,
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
    this(
        scope,
        actor,
        actorId,
        actorEmail,
        authenticationVersion,
        organizationId,
        platformEntityId,
        environment,
        permissions,
        authorizationVersion,
        correlationId,
        causationId,
        serviceGrantId,
        automationRunId,
        initiatedBy,
        authenticatedAt,
        null);
  }

  public ExecutionContext {
    permissions = Set.copyOf(permissions);
    if (actor == Actor.API_KEY
        && (scope != Scope.ORGANIZATION
            || actorEmail != null
            || platformEntityId != null
            || serviceGrantId != null
            || initiatedBy != null
            || authenticatedAt != null
            || automationRunId != null
            || authenticationVersion != 0))
      throw new IllegalArgumentException("API keys require an organization-only machine identity");
    if (scope == Scope.ORGANIZATION && organizationId == null)
      throw new IllegalArgumentException("Organization scope requires an organization");
    if (scope != Scope.ORGANIZATION && organizationId != null)
      throw new IllegalArgumentException("Organization outside organization scope");
    if (actor == null || actorId == null || scope == null)
      throw new IllegalArgumentException("Actor and scope are required");
    if (scope == Scope.ORGANIZATION && environment == null)
      throw new IllegalArgumentException("Organization environment required");
    if (scope != Scope.PLATFORM && platformEntityId != null)
      throw new IllegalArgumentException("Platform entity outside platform scope");
    if (platformEntityId != null && environment == null)
      throw new IllegalArgumentException("Platform data requires an environment");
    if (actor == Actor.SERVICE && (serviceGrantId == null || scope == Scope.IDENTITY))
      throw new IllegalArgumentException("Service execution requires an explicit scoped grant");
    if (automationSource != null
        && (actor != Actor.SERVICE
            || automationRunId == null
            || environment == null
            || (scope == Scope.PLATFORM && platformEntityId == null)))
      throw new IllegalArgumentException("Automation requires a scoped service grant and a run ID");
    if (scope != Scope.ORGANIZATION && permissions.stream().anyMatch(p -> p.startsWith("org:")))
      throw new IllegalArgumentException("Organization permissions outside organization scope");
    if (scope != Scope.PLATFORM && permissions.stream().anyMatch(p -> p.startsWith("platform:")))
      throw new IllegalArgumentException("Platform permissions outside platform scope");
  }
}
