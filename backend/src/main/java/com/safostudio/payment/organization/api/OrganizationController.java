package com.safostudio.payment.organization.api;

import com.safostudio.payment.organization.domain.Invitation;
import com.safostudio.payment.organization.domain.MembershipStatus;
import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.organization.service.InvitationDelivery;
import com.safostudio.payment.organization.service.OrganizationService;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.ContextValue;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

@Controller
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class OrganizationController {
  private final OrganizationService organizations;
  private final InvitationDelivery delivery;

  @QueryMapping
  public List<OrganizationService.View> myOrganizations() {
    return organizations.mine();
  }

  @QueryMapping
  public OrganizationService.View currentOrganization(
      @ContextValue(required = false) UUID organizationId, @ContextValue Environment environment) {
    return organizations.current(organizationId, environment);
  }

  @QueryMapping
  public List<OrganizationService.MemberView> organizationMembers(
      @ContextValue(required = false) UUID organizationId) {
    return organizations.members(organizationId);
  }

  @QueryMapping
  public List<Invitation> organizationInvitations(
      @ContextValue(required = false) UUID organizationId) {
    return organizations.invitations(organizationId);
  }

  @MutationMapping
  public OrganizationService.View createOrganization(
      @Argument String name, @ContextValue(required = false) UUID organizationId) {
    requireIdentityScope(organizationId);
    return organizations.create(name);
  }

  @MutationMapping
  public Invitation inviteOrganizationMember(
      @Argument String email,
      @Argument OrganizationRole role,
      @ContextValue(required = false) UUID organizationId) {
    var dispatch = organizations.invite(organizationId, email, role);
    delivery.deliver(dispatch.invitation().email(), dispatch.organizationName(), dispatch.token());
    return dispatch.invitation();
  }

  @MutationMapping
  public OrganizationService.View acceptOrganizationInvitation(
      @Argument String token, @ContextValue(required = false) UUID organizationId) {
    requireIdentityScope(organizationId);
    return organizations.accept(token);
  }

  @MutationMapping
  public boolean revokeOrganizationInvitation(
      @Argument UUID id, @ContextValue(required = false) UUID organizationId) {
    return organizations.revoke(organizationId, id);
  }

  @MutationMapping
  public OrganizationService.MemberView updateOrganizationMember(
      @Argument UUID id,
      @Argument long version,
      @Argument OrganizationRole role,
      @Argument MembershipStatus status,
      @ContextValue(required = false) UUID organizationId) {
    return organizations.changeMember(organizationId, id, version, role, status);
  }

  @MutationMapping
  public OrganizationService.View transferOrganizationOwnership(
      @Argument UUID memberId,
      @Argument long version,
      @ContextValue(required = false) UUID organizationId) {
    return organizations.transferOwnership(organizationId, memberId, version);
  }

  private void requireIdentityScope(UUID organizationId) {
    if (organizationId != null)
      throw com.safostudio.payment.shared.exception.BusinessException.validationError(
          "Use an identity request without organization selection");
  }
}
