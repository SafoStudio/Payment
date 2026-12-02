package com.safostudio.payment.organization.api;

import com.safostudio.payment.organization.domain.Invitation;
import com.safostudio.payment.organization.domain.MembershipStatus;
import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.organization.service.InvitationDelivery;
import com.safostudio.payment.organization.service.OrganizationService;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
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
  public List<OrganizationService.View> myOrganizations(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> organizations.mine());
  }

  @QueryMapping
  public OrganizationService.View currentOrganization(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext,
        () ->
            organizations.current(
                executionContext.organizationId(), executionContext.environment()));
  }

  @QueryMapping
  public List<OrganizationService.MemberView> organizationMembers(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> organizations.members(executionContext.organizationId()));
  }

  @QueryMapping
  public List<Invitation> organizationInvitations(@ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> organizations.invitations(executionContext.organizationId()));
  }

  @MutationMapping
  public OrganizationService.View createOrganization(
      @Argument String name, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> organizations.create(name));
  }

  @MutationMapping
  public Invitation inviteOrganizationMember(
      @Argument String email,
      @Argument OrganizationRole role,
      @ContextValue ExecutionContext executionContext) {
    var dispatch =
        ExecutionContexts.call(
            executionContext,
            () -> organizations.invite(executionContext.organizationId(), email, role));
    delivery.deliver(dispatch.invitation().email(), dispatch.organizationName(), dispatch.token());
    return dispatch.invitation();
  }

  @MutationMapping
  public OrganizationService.View acceptOrganizationInvitation(
      @Argument String token, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> organizations.accept(token));
  }

  @MutationMapping
  public boolean revokeOrganizationInvitation(
      @Argument UUID id, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> organizations.revoke(executionContext.organizationId(), id));
  }

  @MutationMapping
  public OrganizationService.MemberView updateOrganizationMember(
      @Argument UUID id,
      @Argument long version,
      @Argument OrganizationRole role,
      @Argument MembershipStatus status,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext,
        () ->
            organizations.changeMember(
                executionContext.organizationId(), id, version, role, status));
  }

  @MutationMapping
  public OrganizationService.View transferOrganizationOwnership(
      @Argument UUID memberId,
      @Argument long version,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext,
        () ->
            organizations.transferOwnership(executionContext.organizationId(), memberId, version));
  }
}
