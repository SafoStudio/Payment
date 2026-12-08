package com.safostudio.payment.user.api;

import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.Permissions;
import com.safostudio.payment.user.api.input.CreateUserInput;
import com.safostudio.payment.user.api.input.UpdateMeInput;
import com.safostudio.payment.user.api.input.UpdateUserInput;
import com.safostudio.payment.user.api.input.UserFilterInput;
import com.safostudio.payment.user.dto.CreateUserRequest;
import com.safostudio.payment.user.dto.UpdateMeRequest;
import com.safostudio.payment.user.dto.UpdateUserRequest;
import com.safostudio.payment.user.dto.UserPageResponse;
import com.safostudio.payment.user.dto.UserResponse;
import com.safostudio.payment.user.service.UserQueryService;
import com.safostudio.payment.user.service.UserService;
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
public class UserController {

  private final UserService userService;
  private final UserQueryService userQueryService;

  @PreAuthorize("isAuthenticated()")
  @QueryMapping
  public UserResponse me(@ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, userService::getCurrentUser);
  }

  @PreAuthorize("hasAuthority('" + Permissions.Platform.USER_READ + "')")
  @QueryMapping
  public UserResponse user(@Argument UUID id, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> userService.getUser(id));
  }

  @PreAuthorize("hasAuthority('" + Permissions.Platform.USER_READ + "')")
  @QueryMapping
  public UserResponse userByEmail(
      @Argument String email, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> userService.getUserByEmail(email));
  }

  @PreAuthorize("hasAuthority('" + Permissions.Platform.USER_READ + "')")
  @QueryMapping
  public UserPageResponse users(
      @Argument UserFilterInput filter,
      @Argument Integer limit,
      @Argument String after,
      @ContextValue ExecutionContext executionContext) {
    String status = statusCode(filter);
    String roleCode = platformRoleCode(filter);
    return ExecutionContexts.call(
        executionContext, () -> userQueryService.getUsers(status, roleCode, limit, after));
  }

  private static String statusCode(UserFilterInput filter) {
    return filter == null || filter.status() == null ? null : filter.status().name();
  }

  private static String platformRoleCode(UserFilterInput filter) {
    return filter == null || filter.platformRole() == null ? null : filter.platformRole().name();
  }

  @PreAuthorize("hasAuthority('" + Permissions.Platform.USER_READ + "')")
  @QueryMapping
  public List<UserResponse> activeUsers(@ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, userService::getActiveUsers);
  }

  @PreAuthorize("hasAuthority('" + Permissions.Platform.USER_MANAGE + "')")
  @MutationMapping
  public UserResponse createUser(
      @Argument CreateUserInput input, @ContextValue ExecutionContext executionContext) {
    CreateUserRequest request =
        CreateUserRequest.builder()
            .email(input.email())
            .phone(input.phone())
            .firstName(input.firstName())
            .lastName(input.lastName())
            .build();
    return ExecutionContexts.call(executionContext, () -> userService.createUser(request));
  }

  /**
   * Self-service profile update. Only the authenticated user's own record is touched; email is
   * excluded on purpose (login identifier, separate flow).
   */
  @PreAuthorize("isAuthenticated()")
  @MutationMapping
  public UserResponse updateMe(
      @Argument UpdateMeInput input, @ContextValue ExecutionContext executionContext) {
    UpdateMeRequest request =
        UpdateMeRequest.builder()
            .phone(input.phone())
            .firstName(input.firstName())
            .lastName(input.lastName())
            .build();
    return ExecutionContexts.call(executionContext, () -> userService.updateCurrentUser(request));
  }

  @PreAuthorize("hasAuthority('" + Permissions.Platform.USER_MANAGE + "')")
  @MutationMapping
  public UserResponse updateUser(
      @Argument UUID id,
      @Argument UpdateUserInput input,
      @ContextValue ExecutionContext executionContext) {
    UpdateUserRequest request =
        UpdateUserRequest.builder()
            .email(input.email())
            .phone(input.phone())
            .firstName(input.firstName())
            .lastName(input.lastName())
            .build();
    return ExecutionContexts.call(executionContext, () -> userService.updateUser(id, request));
  }

  @PreAuthorize("hasAuthority('" + Permissions.Platform.USER_MANAGE + "')")
  @MutationMapping
  public UserResponse blockUser(
      @Argument UUID id, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> userService.blockUser(id));
  }

  @PreAuthorize("hasAuthority('" + Permissions.Platform.USER_MANAGE + "')")
  @MutationMapping
  public UserResponse activateUser(
      @Argument UUID id, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> userService.activateUser(id));
  }

  @PreAuthorize("hasAuthority('" + Permissions.Platform.USER_MANAGE + "')")
  @MutationMapping
  public UserResponse deleteUser(
      @Argument UUID id, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> userService.deleteUser(id));
  }

  @PreAuthorize("hasAuthority('" + Permissions.Platform.USER_READ + "')")
  @QueryMapping
  public List<UserResponse> usersByPlatformRole(
      @Argument com.safostudio.payment.user.domain.PlatformRole platformRole,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> userService.getUsersByRoleCode(platformRole.name()));
  }
}
