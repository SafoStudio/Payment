package com.safostudio.payment.organization.service;

import com.safostudio.payment.organization.domain.Membership;
import com.safostudio.payment.organization.domain.MembershipStatus;
import com.safostudio.payment.organization.domain.Organization;
import com.safostudio.payment.organization.domain.OrganizationStatus;
import com.safostudio.payment.organization.repository.OrganizationRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.exception.ErrorCode;
import com.safostudio.payment.shared.security.AppUserDetails;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Actor;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContext.Scope;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

/**
 * Single membership authority for request resolution and service-side reauthorization. No cache.
 */
@Service
@RequiredArgsConstructor
public class OrganizationAuthorization
    implements com.safostudio.payment.shared.security.TenantAuthorization {
  private final OrganizationRepository repository;
  private final MemberIdentityDirectory identities;
  private final ExecutionTransactions transactions;

  @Value("${payment.platform.entity-id:10000000-0000-0000-0000-000000000001}")
  private UUID platformEntityId;

  @Override
  public void require(ExecutionContext context, String permission) {
    require(context, context.organizationId(), permission, false);
  }

  /** Server-owned entity selection; a client header is never an entity grant. */
  public ExecutionContext resolvePlatformData(Environment environment, String requestId) {
    var c = resolve(null, environment, true, requestId);
    return new ExecutionContext(
        c.scope(),
        c.actor(),
        c.actorId(),
        c.actorEmail(),
        c.authenticationVersion(),
        null,
        platformEntityId,
        environment,
        c.permissions(),
        c.authorizationVersion(),
        c.correlationId(),
        c.causationId(),
        null,
        null,
        null,
        c.authenticatedAt());
  }

  public ExecutionContext resolve(
      UUID org, Environment environment, boolean platform, String requestId) {
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null
        || !authentication.isAuthenticated()
        || !(authentication.getPrincipal() instanceof AppUserDetails user)
        || !user.isEnabled()) throw denied();
    var identity =
        new ExecutionContext(
            Scope.IDENTITY,
            Actor.USER,
            user.getUserId(),
            user.getUsername(),
            user.getAuthVersion(),
            null,
            null,
            null,
            Set.of(),
            user.getAuthVersion(),
            requestId,
            null,
            null,
            null,
            null,
            user.getAuthenticatedAt());
    return transactions.read(
        identity,
        () -> {
          activeIdentity(identity, false);
          if (org != null) {
            activeIdentity(identity, true);
            if (platform || environment != Environment.SANDBOX) throw denied();
            var member = membership(org, identity.actorId());
            var organization =
                repository.find(org, false).orElseThrow(OrganizationAuthorization::denied);
            return organization(
                identity,
                org,
                environment,
                permissions(organization, member, environment),
                member.version());
          }
          if (platform) {
            var permissions =
                user.getAuthorities().stream()
                    .map(GrantedAuthority::getAuthority)
                    .filter(Objects::nonNull)
                    .filter(a -> a.startsWith("platform:"))
                    .collect(Collectors.toSet());
            if (permissions.isEmpty()) throw denied();
            return new ExecutionContext(
                Scope.PLATFORM,
                identity.actor(),
                identity.actorId(),
                identity.actorEmail(),
                identity.authenticationVersion(),
                null,
                null,
                null,
                permissions,
                identity.authorizationVersion(),
                requestId,
                null,
                null,
                null,
                null,
                identity.authenticatedAt());
          }
          return identity;
        });
  }

  public Membership require(ExecutionContext context, UUID org, String permission, boolean lock) {
    if (context.scope() != Scope.ORGANIZATION
        || !context.organizationId().equals(org)
        || context.actor() != Actor.USER
        || context.environment() != Environment.SANDBOX
        || !context.permissions().contains(permission)) throw denied();
    activeIdentity(context, true);
    var organization = repository.find(org, lock).orElseThrow(OrganizationAuthorization::denied);
    var member = membership(org, context.actorId());
    if (member.version() != context.authorizationVersion()
        || !permissions(organization, member, context.environment()).contains(permission))
      throw denied();
    return member;
  }

  public MemberIdentityDirectory.Identity requireIdentity(
      ExecutionContext context, boolean verified) {
    if (context.scope() != Scope.IDENTITY || context.actor() != Actor.USER) throw denied();
    return activeIdentity(context, verified);
  }

  private MemberIdentityDirectory.Identity activeIdentity(
      ExecutionContext context, boolean verified) {
    var identity = identities.requireActive(context.actorId());
    if (identity.authVersion() != context.authenticationVersion()) throw denied();
    if (verified && !identity.emailVerified())
      throw new BusinessException(
          ErrorCode.EMAIL_NOT_VERIFIED, "Verify your email before using an organization");
    return identity;
  }

  private Membership membership(UUID org, UUID actor) {
    return repository
        .findMembership(org, actor)
        .filter(m -> m.status() == MembershipStatus.ACTIVE)
        .orElseThrow(OrganizationAuthorization::denied);
  }

  public static Set<String> permissions(
      Organization org, Membership member, Environment environment) {
    if (member.status() != MembershipStatus.ACTIVE) return Set.of();
    return member.role().permissions(environment).stream()
        .filter(
            p ->
                org.status() == OrganizationStatus.ACTIVE
                    || p.equals(Permissions.Organization.ORGANIZATION_READ)
                    || p.equals(Permissions.Organization.MEMBER_READ))
        .collect(Collectors.toUnmodifiableSet());
  }

  /**
   * Only onboarding use cases can derive this restricted transaction scope from a verified
   * identity.
   */
  ExecutionContext bootstrap(ExecutionContext identity, UUID org) {
    if (identity.scope() != Scope.IDENTITY) throw denied();
    return organization(identity, org, Environment.SANDBOX, Set.of(), 0);
  }

  private static ExecutionContext organization(
      ExecutionContext identity, UUID org, Environment env, Set<String> permissions, long version) {
    return new ExecutionContext(
        Scope.ORGANIZATION,
        identity.actor(),
        identity.actorId(),
        identity.actorEmail(),
        identity.authenticationVersion(),
        org,
        null,
        env,
        permissions,
        version,
        identity.correlationId(),
        identity.causationId(),
        null,
        null,
        null,
        identity.authenticatedAt());
  }

  private static AccessDeniedException denied() {
    return new AccessDeniedException("Access denied");
  }
}
