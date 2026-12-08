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
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import com.safostudio.payment.shared.security.SecureTokens;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NonNull;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class OrganizationService {
  private static final String INVALID_INVITATION = "Invitation is invalid or expired";
  private static final String INVITATION_TOKEN_PATTERN = "[A-Za-z0-9_-]{43}";
  private static final String EMAIL_PATTERN = "^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$";
  private static final String ROLE_DETAIL_PREFIX = "role=";
  private final OrganizationRepository repository;
  private final MemberIdentityDirectory identities;
  private final AuditLogService audit;
  private final OrganizationAuthorization authorization;
  private final ExecutionTransactions transactions;

  public record View(Organization organization, Membership membership, List<String> permissions) {}

  public record MemberView(Membership membership, String email, String fullName) {}

  public record InvitationDispatch(Invitation invitation, String organizationName, String token) {
    @Override
    public @NonNull String toString() {
      return "InvitationDispatch[id=" + invitation.id() + ", token=REDACTED]";
    }
  }

  public View create(String name) {
    var requestContext = ExecutionContexts.require();
    UUID orgId = UUID.randomUUID();
    return transactions.write(
        authorization.bootstrap(requestContext, orgId),
        () -> {
          var identity = authorization.requireIdentity(requestContext, true);
          if (name == null || name.strip().length() < 2 || name.strip().length() > 160)
            throw invalid("Organization name must contain 2 to 160 characters");
          Organization org = repository.insert(orgId, name.strip(), identity.id());
          repository.addMember(org.id(), identity.id(), OrganizationRole.OWNER);
          log(org.id(), org.id(), "ORGANIZATION_CREATED", "Organization created");
          return view(
              org,
              repository.findMembership(org.id(), identity.id()).orElseThrow(),
              Environment.SANDBOX);
        });
  }

  public List<View> mine() {
    return transactions.read(
        ExecutionContexts.require(),
        () -> {
          authorization.requireIdentity(ExecutionContexts.require(), false);
          UUID actor = ExecutionContexts.require().actorId();
          identities.requireActive(actor);
          return repository.findForUser(actor).stream()
              .map(
                  org ->
                      view(
                          org,
                          repository.findMembership(org.id(), actor).orElseThrow(),
                          Environment.SANDBOX))
              .toList();
        });
  }

  public View current(UUID organizationId, Environment environment) {
    return transactions.read(
        ExecutionContexts.require(),
        () -> {
          Membership member =
              authorize(organizationId, Permissions.Organization.ORGANIZATION_READ, environment);
          return view(
              repository.find(organizationId, false).orElseThrow(OrganizationService::denied),
              member,
              environment);
        });
  }

  public List<MemberView> members(UUID organizationId) {
    return transactions.read(
        ExecutionContexts.require(),
        () -> {
          authorize(organizationId, Permissions.Organization.MEMBER_READ, Environment.SANDBOX);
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
        });
  }

  public List<Invitation> invitations(UUID org) {
    return transactions.read(
        ExecutionContexts.require(),
        () -> {
          authorize(org, Permissions.Organization.MEMBER_INVITE, Environment.SANDBOX);
          return repository.invitations(org).stream()
              .map(
                  i ->
                      i.status() == InvitationStatus.PENDING
                              && !i.expiresAt().isAfter(Instant.now())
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
        });
  }

  public InvitationDispatch invite(UUID org, String email, OrganizationRole role) {
    return transactions.write(
        ExecutionContexts.require(),
        () -> {
          Membership inviter = lockAuthorized(org, Permissions.Organization.MEMBER_INVITE);
          requireAssignable(inviter, role);
          String normalized = email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
          if (normalized.length() > 255 || !normalized.matches(EMAIL_PATTERN))
            throw invalid("A valid email is required");
          String token = SecureTokens.create();
          Invitation invitation =
              repository.insertInvitation(
                  org,
                  normalized,
                  role,
                  SecureTokens.hash(token),
                  ExecutionContexts.require().actorId(),
                  Instant.now().plus(Duration.ofHours(72)));
          log(org, invitation.id(), "INVITATION_CREATED", ROLE_DETAIL_PREFIX + role);
          return new InvitationDispatch(
              invitation, repository.find(org, false).orElseThrow().name(), token);
        });
  }

  public View accept(String token) {
    var requestContext = ExecutionContexts.require();
    Invitation initial =
        transactions.read(
            requestContext,
            () -> {
              var identity = verifiedActor();
              return findInvitationForActor(token, identity.email());
            });
    return transactions.write(
        authorization.bootstrap(requestContext, initial.organizationId()),
        () -> {
          var identity = authorization.requireIdentity(requestContext, true);
          return completeInvitation(initial, identity.id(), token);
        });
  }

  private Invitation findInvitationForActor(String token, String email) {
    if (token == null || !token.matches(INVITATION_TOKEN_PATTERN)) throw invalid(INVALID_INVITATION);
    Invitation invitation =
        repository
            .findInvitationByHash(SecureTokens.hash(token), false)
            .orElseThrow(() -> invalid(INVALID_INVITATION));
    if (!invitation.email().equals(email)) throw invalid(INVALID_INVITATION);
    return invitation;
  }

  private View completeInvitation(Invitation initial, UUID userId, String token) {
    String hash = SecureTokens.hash(token);
    Organization org =
        repository
            .find(initial.organizationId(), true)
            .orElseThrow(() -> invalid(INVALID_INVITATION));
    requireActive(org);
    Invitation invitation =
        repository
            .findInvitationByHash(hash, true)
            .orElseThrow(() -> invalid(INVALID_INVITATION));
    validatePendingInvitation(invitation);
    validateInviter(org, invitation);
    addInvitedMember(org, invitation, userId);
    repository.acceptInvitation(org.id(), invitation.id(), userId);
    log(org.id(), invitation.id(), "INVITATION_ACCEPTED", ROLE_DETAIL_PREFIX + invitation.role());
    return view(
        org, repository.findMembership(org.id(), userId).orElseThrow(), Environment.SANDBOX);
  }

  private static void validatePendingInvitation(Invitation invitation) {
    if (invitation.status() != InvitationStatus.PENDING
        || !invitation.expiresAt().isAfter(Instant.now())) throw invalid(INVALID_INVITATION);
  }

  private void validateInviter(Organization org, Invitation invitation) {
    identities.requireActive(invitation.invitedBy());
    Membership inviter =
        repository
            .findMembership(org.id(), invitation.invitedBy())
            .filter(m -> m.status() == MembershipStatus.ACTIVE)
            .orElseThrow(OrganizationService::denied);
    requireAssignable(inviter, invitation.role());
  }

  private void addInvitedMember(Organization org, Invitation invitation, UUID userId) {
    var existing = repository.findMembership(org.id(), userId);
    if (existing.isPresent() && existing.get().status() != MembershipStatus.REMOVED)
      throw invalid("You already belong to this organization");
    if (existing.isPresent()) update(existing.get(), invitation.role(), MembershipStatus.ACTIVE);
    else repository.addMember(org.id(), userId, invitation.role());
  }

  public boolean revoke(UUID org, UUID invitationId) {
    return transactions.write(
        ExecutionContexts.require(),
        () -> {
          lockAuthorized(org, Permissions.Organization.MEMBER_INVITE);
          boolean revoked = repository.revokeInvitation(org, invitationId);
          if (revoked) log(org, invitationId, "INVITATION_REVOKED", "Invitation revoked");
          return revoked;
        });
  }

  public MemberView changeMember(
      UUID org, UUID memberId, long version, OrganizationRole role, MembershipStatus status) {
    return transactions.write(
        ExecutionContexts.require(),
        () -> {
          if (version < 0 || memberId == null || role == null || status == null)
            throw invalid("Invalid membership change");
          Membership manager = lockAuthorized(org, Permissions.Organization.MEMBER_MANAGE);
          Membership target =
              repository.findMember(org, memberId).orElseThrow(OrganizationService::denied);
          if (target.version() != version) throw conflict();
          validateMemberRoleChange(manager, target, role);
          requireAssignable(manager, role);
          validateMemberActivation(target.userId(), status);
          update(target, role, status);
          log(org, memberId, "MEMBERSHIP_CHANGED", ROLE_DETAIL_PREFIX + role + ";status=" + status);
          var identity = identities.findByIds(List.of(target.userId())).get(target.userId());
          return new MemberView(
              repository.findMember(org, memberId).orElseThrow(),
              identity.email(),
              identity.fullName());
        });
  }

  private static void validateMemberRoleChange(
      Membership manager, Membership target, OrganizationRole role) {
    if (target.role() == OrganizationRole.OWNER)
      throw invalid("Transfer ownership before changing the owner");
    if (manager.role() != OrganizationRole.OWNER
        && (target.role() == OrganizationRole.ADMIN || role == OrganizationRole.ADMIN))
      throw denied();
  }

  private void validateMemberActivation(UUID userId, MembershipStatus status) {
    if (status != MembershipStatus.ACTIVE) return;
    if (!identities.requireActive(userId).emailVerified())
      throw invalid("Member email must be verified");
  }

  public View transferOwnership(UUID org, UUID newOwnerMemberId, long version) {
    return transactions.write(
        ExecutionContexts.require(),
        () -> {
          if (version < 0 || newOwnerMemberId == null) throw invalid("Invalid ownership transfer");
          Membership owner = lockAuthorized(org, Permissions.Organization.OWNERSHIP_TRANSFER);
          if (ExecutionContexts.require()
              .authenticatedAt()
              .isBefore(Instant.now().minus(Duration.ofMinutes(5))))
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
        });
  }

  private Membership authorize(UUID org, String permission, Environment environment) {
    var context = ExecutionContexts.require();
    if (context.environment() != environment) throw denied();
    return authorization.require(context, org, permission, false);
  }

  private Membership lockAuthorized(UUID org, String permission) {
    return authorization.require(ExecutionContexts.require(), org, permission, true);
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
    return new View(
        org,
        member,
        OrganizationAuthorization.permissions(org, member, environment).stream().sorted().toList());
  }

  private MemberIdentityDirectory.Identity verifiedActor() {
    return authorization.requireIdentity(ExecutionContexts.require(), true);
  }

  private void requireActive(Organization organization) {
    if (organization.status() != OrganizationStatus.ACTIVE)
      throw new BusinessException(
          ErrorCode.ORGANIZATION_NOT_ACTIVE,
          "Organization changes are unavailable in its current state");
  }

  private void log(UUID org, UUID subject, String action, String result) {
    audit.recordOrganization(
        org,
        subject,
        action,
        ExecutionContexts.require().actorId(),
        result,
        ExecutionContexts.require().correlationId());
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
