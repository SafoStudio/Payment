package com.safostudio.payment.organization.service;

import com.safostudio.payment.ledger.audit.service.AuditLogService;
import com.safostudio.payment.organization.domain.Invitation;
import com.safostudio.payment.organization.domain.InvitationStatus;
import com.safostudio.payment.organization.domain.Membership;
import com.safostudio.payment.organization.domain.MembershipStatus;
import com.safostudio.payment.organization.domain.Organization;
import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.organization.domain.OrganizationStatus;
import com.safostudio.payment.organization.repository.OrganizationRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.exception.ErrorCode;
import com.safostudio.payment.shared.security.AppUserDetails;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.SecureTokens;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class OrganizationService {
  private final OrganizationRepository repository;
  private final MemberIdentityDirectory identities;
  private final AuditLogService audit;

  public record View(Organization organization, Membership membership, List<String> permissions) {}

  public record MemberView(Membership membership, String email, String fullName) {}

  public record InvitationDispatch(Invitation invitation, String organizationName, String token) {
    @Override
    public String toString() {
      return "InvitationDispatch[id=" + invitation.id() + ", token=REDACTED]";
    }
  }

  @Transactional
  public View create(String name) {
    var identity = verifiedActor();
    if (name == null || name.strip().length() < 2 || name.strip().length() > 160)
      throw invalid("Organization name must contain 2 to 160 characters");
    Organization org = repository.insert(name.strip(), identity.id());
    repository.selectContext(org.id());
    repository.addMember(org.id(), identity.id(), OrganizationRole.OWNER);
    log(org.id(), org.id(), "ORGANIZATION_CREATED", "Organization created");
    return view(
        org, repository.findMembership(org.id(), identity.id()).orElseThrow(), Environment.SANDBOX);
  }

  @Transactional(readOnly = true)
  public List<View> mine() {
    UUID actor = actor().getUserId();
    identities.requireActive(actor);
    return repository.findForUser(actor).stream()
        .map(
            org ->
                view(
                    org,
                    repository.findMembership(org.id(), actor).orElseThrow(),
                    Environment.SANDBOX))
        .toList();
  }

  @Transactional(readOnly = true)
  public View current(UUID organizationId, Environment environment) {
    Membership member = authorize(organizationId, "org:organization:read", environment);
    return view(
        repository.find(organizationId, false).orElseThrow(OrganizationService::denied),
        member,
        environment);
  }

  @Transactional(readOnly = true)
  public List<MemberView> members(UUID organizationId) {
    authorize(organizationId, "org:member:read", Environment.SANDBOX);
    var members = repository.members(organizationId);
    var directory = identities.findByIds(members.stream().map(Membership::userId).toList());
    return members.stream()
        .map(
            m -> {
              var identity = directory.get(m.userId());
              return new MemberView(
                  m,
                  identity == null ? "" : identity.email(),
                  identity == null ? "Former member" : identity.fullName());
            })
        .toList();
  }

  @Transactional(readOnly = true)
  public List<Invitation> invitations(UUID org) {
    authorize(org, "org:member:invite", Environment.SANDBOX);
    return repository.invitations(org).stream()
        .map(
            i ->
                i.status() == InvitationStatus.PENDING && !i.expiresAt().isAfter(Instant.now())
                    ? new Invitation(
                        i.id(),
                        i.organizationId(),
                        i.email(),
                        i.role(),
                        InvitationStatus.EXPIRED,
                        i.invitedBy(),
                        i.expiresAt(),
                        i.createdAt())
                    : i)
        .toList();
  }

  @Transactional
  public InvitationDispatch invite(UUID org, String email, OrganizationRole role) {
    Membership inviter = lockAuthorized(org, "org:member:invite");
    requireAssignable(inviter, role);
    String normalized = email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
    if (normalized.length() > 255 || !normalized.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$"))
      throw invalid("A valid email is required");
    String token = SecureTokens.create();
    Invitation invitation =
        repository.insertInvitation(
            org,
            normalized,
            role,
            SecureTokens.hash(token),
            actor().getUserId(),
            Instant.now().plus(Duration.ofHours(72)));
    log(org, invitation.id(), "INVITATION_CREATED", "role=" + role);
    return new InvitationDispatch(
        invitation, repository.find(org, false).orElseThrow().name(), token);
  }

  @Transactional
  public View accept(String token) {
    var identity = verifiedActor();
    if (token == null || !token.matches("[A-Za-z0-9_-]{43}"))
      throw invalid("Invitation is invalid or expired");
    String hash = SecureTokens.hash(token);
    Invitation initial =
        repository
            .findInvitationByHash(hash, false)
            .orElseThrow(() -> invalid("Invitation is invalid or expired"));
    if (!initial.email().equals(identity.email()))
      throw invalid("Invitation is invalid or expired");
    repository.selectContext(initial.organizationId());
    Organization org =
        repository
            .find(initial.organizationId(), true)
            .orElseThrow(() -> invalid("Invitation is invalid or expired"));
    requireActive(org);
    Invitation invitation =
        repository
            .findInvitationByHash(hash, true)
            .orElseThrow(() -> invalid("Invitation is invalid or expired"));
    if (invitation.status() != InvitationStatus.PENDING
        || !invitation.expiresAt().isAfter(Instant.now()))
      throw invalid("Invitation is invalid or expired");
    identities.requireActive(invitation.invitedBy());
    Membership inviter =
        repository
            .findMembership(org.id(), invitation.invitedBy())
            .filter(m -> m.status() == MembershipStatus.ACTIVE)
            .orElseThrow(OrganizationService::denied);
    requireAssignable(inviter, invitation.role());
    var existing = repository.findMembership(org.id(), identity.id());
    if (existing.isPresent() && existing.get().status() != MembershipStatus.REMOVED)
      throw invalid("You already belong to this organization");
    if (existing.isPresent()) update(existing.get(), invitation.role(), MembershipStatus.ACTIVE);
    else repository.addMember(org.id(), identity.id(), invitation.role());
    repository.acceptInvitation(org.id(), invitation.id(), identity.id());
    log(org.id(), invitation.id(), "INVITATION_ACCEPTED", "role=" + invitation.role());
    return view(
        org, repository.findMembership(org.id(), identity.id()).orElseThrow(), Environment.SANDBOX);
  }

  @Transactional
  public boolean revoke(UUID org, UUID invitationId) {
    lockAuthorized(org, "org:member:invite");
    boolean revoked = repository.revokeInvitation(org, invitationId);
    if (revoked) log(org, invitationId, "INVITATION_REVOKED", "Invitation revoked");
    return revoked;
  }

  @Transactional
  public MemberView changeMember(
      UUID org, UUID memberId, long version, OrganizationRole role, MembershipStatus status) {
    Membership manager = lockAuthorized(org, "org:member:manage");
    Membership target =
        repository.findMember(org, memberId).orElseThrow(OrganizationService::denied);
    if (target.version() != version) throw conflict();
    if (target.role() == OrganizationRole.OWNER)
      throw invalid("Transfer ownership before changing the owner");
    if (manager.role() != OrganizationRole.OWNER
        && (target.role() == OrganizationRole.ADMIN || role == OrganizationRole.ADMIN))
      throw denied();
    requireAssignable(manager, role);
    if (status == MembershipStatus.ACTIVE) {
      var identity = identities.requireActive(target.userId());
      if (!identity.emailVerified()) throw invalid("Member email must be verified");
    }
    update(target, role, status);
    log(org, memberId, "MEMBERSHIP_CHANGED", "role=" + role + ";status=" + status);
    var identity = identities.findByIds(List.of(target.userId())).get(target.userId());
    return new MemberView(
        repository.findMember(org, memberId).orElseThrow(), identity.email(), identity.fullName());
  }

  @Transactional
  public View transferOwnership(UUID org, UUID newOwnerMemberId, long version) {
    Membership owner = lockAuthorized(org, "org:ownership:transfer");
    if (actor().getAuthenticatedAt().isBefore(Instant.now().minus(Duration.ofMinutes(5))))
      throw new BusinessException(
          ErrorCode.RECENT_AUTH_REQUIRED, "Sign in again before transferring ownership");
    Membership target =
        repository.findMember(org, newOwnerMemberId).orElseThrow(OrganizationService::denied);
    if (target.version() != version) throw conflict();
    if (target.id().equals(owner.id()) || target.status() != MembershipStatus.ACTIVE)
      throw invalid("Choose another active member");
    if (!identities.requireActive(target.userId()).emailVerified())
      throw invalid("New owner email must be verified");
    update(owner, OrganizationRole.ADMIN, MembershipStatus.ACTIVE);
    update(target, OrganizationRole.OWNER, MembershipStatus.ACTIVE);
    log(org, target.id(), "OWNER_TRANSFERRED", "Ownership transferred");
    return view(
        repository.find(org, false).orElseThrow(),
        repository.findMember(org, owner.id()).orElseThrow(),
        Environment.SANDBOX);
  }

  private Membership authorize(UUID org, String permission, Environment environment) {
    verifiedActor();
    if (org == null || environment != Environment.SANDBOX)
      throw denied(); // LIVE readiness is introduced with provider onboarding.
    Membership membership =
        repository
            .findMembership(org, actor().getUserId())
            .filter(m -> m.status() == MembershipStatus.ACTIVE)
            .orElseThrow(OrganizationService::denied);
    if (!membership.role().permissions(environment).contains(permission)) throw denied();
    repository.selectContext(org);
    return membership;
  }

  private Membership lockAuthorized(UUID org, String permission) {
    authorize(org, permission, Environment.SANDBOX);
    Organization organization = repository.find(org, true).orElseThrow(OrganizationService::denied);
    requireActive(organization);
    return authorize(org, permission, Environment.SANDBOX);
  }

  private void requireAssignable(Membership manager, OrganizationRole role) {
    if (role == null || role == OrganizationRole.OWNER)
      throw invalid("OWNER can only be assigned by ownership transfer");
    if (manager.role() != OrganizationRole.OWNER && manager.role() != OrganizationRole.ADMIN)
      throw denied();
    if (role == OrganizationRole.ADMIN && manager.role() != OrganizationRole.OWNER) throw denied();
  }

  private void update(Membership member, OrganizationRole role, MembershipStatus status) {
    if (status == null) throw invalid("Membership status is required");
    if (!repository.updateMember(member, role, status)) throw conflict();
  }

  private View view(Organization org, Membership member, Environment environment) {
    if (member.status() != MembershipStatus.ACTIVE) return new View(org, member, List.of());
    var permissions = member.role().permissions(environment).stream();
    if (org.status() != OrganizationStatus.ACTIVE) {
      permissions =
          permissions.filter(p -> p.equals("org:organization:read") || p.equals("org:member:read"));
    }
    return new View(org, member, permissions.sorted().toList());
  }

  private MemberIdentityDirectory.Identity verifiedActor() {
    var identity = identities.requireActive(actor().getUserId());
    if (!identity.emailVerified())
      throw new BusinessException(
          ErrorCode.EMAIL_NOT_VERIFIED, "Verify your email before using an organization");
    return identity;
  }

  private AppUserDetails actor() {
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null
        || !authentication.isAuthenticated()
        || !(authentication.getPrincipal() instanceof AppUserDetails user)) throw denied();
    return user;
  }

  private void requireActive(Organization organization) {
    if (organization.status() != OrganizationStatus.ACTIVE)
      throw new BusinessException(
          ErrorCode.ORGANIZATION_NOT_ACTIVE,
          "Organization changes are unavailable in its current state");
  }

  private void log(UUID org, UUID subject, String action, String result) {
    audit.recordOrganization(
        org, subject, action, actor().getUserId(), result, UUID.randomUUID().toString());
  }

  private static AccessDeniedException denied() {
    return new AccessDeniedException("Organization access denied");
  }

  private static BusinessException invalid(String message) {
    return new BusinessException(ErrorCode.VALIDATION_ERROR, message);
  }

  private static BusinessException conflict() {
    return new BusinessException(
        ErrorCode.CONFLICT, "Membership changed; reload before trying again");
  }
}
