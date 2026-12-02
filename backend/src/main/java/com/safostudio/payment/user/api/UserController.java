package com.safostudio.payment.user.api;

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
  public UserResponse me() {
    return userService.getCurrentUser();
  }

  @PreAuthorize("hasAuthority('platform:user:read')")
  @QueryMapping
  public UserResponse user(@Argument UUID id) {
    return userService.getUser(id);
  }

  @PreAuthorize("hasAuthority('platform:user:read')")
  @QueryMapping
  public UserResponse userByEmail(@Argument String email) {
    return userService.getUserByEmail(email);
  }

  @PreAuthorize("hasAuthority('platform:user:read')")
  @QueryMapping
  public UserPageResponse users(
      @Argument UserFilterInput filter, @Argument Integer limit, @Argument String after) {
    String status = filter != null && filter.status() != null ? filter.status().name() : null;
    String roleCode =
        filter != null
            ? (filter.platformRole() == null ? null : filter.platformRole().name())
            : null;

    return userQueryService.getUsers(status, roleCode, limit, after);
  }

  @PreAuthorize("hasAuthority('platform:user:read')")
  @QueryMapping
  public List<UserResponse> activeUsers() {
    return userService.getActiveUsers();
  }

  @PreAuthorize("hasAuthority('platform:user:manage')")
  @MutationMapping
  public UserResponse createUser(@Argument CreateUserInput input) {
    CreateUserRequest request =
        CreateUserRequest.builder()
            .email(input.email())
            .phone(input.phone())
            .firstName(input.firstName())
            .lastName(input.lastName())
            .build();
    return userService.createUser(request);
  }

  /**
   * Self-service profile update. Only the authenticated user's own record is touched; email is
   * excluded on purpose (login identifier, separate flow).
   */
  @PreAuthorize("isAuthenticated()")
  @MutationMapping
  public UserResponse updateMe(@Argument UpdateMeInput input) {
    UpdateMeRequest request =
        UpdateMeRequest.builder()
            .phone(input.phone())
            .firstName(input.firstName())
            .lastName(input.lastName())
            .build();
    return userService.updateCurrentUser(request);
  }

  @PreAuthorize("hasAuthority('platform:user:manage')")
  @MutationMapping
  public UserResponse updateUser(@Argument UUID id, @Argument UpdateUserInput input) {
    UpdateUserRequest request =
        UpdateUserRequest.builder()
            .email(input.email())
            .phone(input.phone())
            .firstName(input.firstName())
            .lastName(input.lastName())
            .build();
    return userService.updateUser(id, request);
  }

  @PreAuthorize("hasAuthority('platform:user:manage')")
  @MutationMapping
  public UserResponse blockUser(@Argument UUID id) {
    return userService.blockUser(id);
  }

  @PreAuthorize("hasAuthority('platform:user:manage')")
  @MutationMapping
  public UserResponse activateUser(@Argument UUID id) {
    return userService.activateUser(id);
  }

  @PreAuthorize("hasAuthority('platform:user:manage')")
  @MutationMapping
  public UserResponse deleteUser(@Argument UUID id) {
    return userService.deleteUser(id);
  }

  @PreAuthorize("hasAuthority('platform:user:read')")
  @QueryMapping
  public List<UserResponse> usersByPlatformRole(
      @Argument com.safostudio.payment.user.domain.PlatformRole platformRole) {
    return userService.getUsersByRoleCode(platformRole.name());
  }
}
