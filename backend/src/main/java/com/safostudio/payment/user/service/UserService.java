package com.safostudio.payment.user.service;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.AppUserDetails;
import com.safostudio.payment.shared.security.ExecutionContext.Scope;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.Permissions;
import com.safostudio.payment.user.domain.PlatformRole;
import com.safostudio.payment.user.domain.User;
import com.safostudio.payment.user.dto.CreateUserRequest;
import com.safostudio.payment.user.dto.UpdateMeRequest;
import com.safostudio.payment.user.dto.UpdateUserRequest;
import com.safostudio.payment.user.dto.UserResponse;
import com.safostudio.payment.user.repository.PlatformRoleRepository;
import com.safostudio.payment.user.repository.UserRepository;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.webauthn.management.PublicKeyCredentialUserEntityRepository;
import org.springframework.security.web.webauthn.management.UserCredentialRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class UserService {

  private static final String MSG_INVALID_EMAIL = "Invalid email";
  private static final String MSG_INVALID_PHONE = "Invalid phone";
  private static final String MSG_INVALID_NAME = "Names must contain 2 to 100 characters";

  private final UserRepository users;
  private final PlatformRoleRepository roles;
  private final PublicKeyCredentialUserEntityRepository userEntities;
  private final UserCredentialRepository userCredentials;

  @Transactional
  public UserResponse createUser(CreateUserRequest request) {
    platform(Permissions.Platform.USER_MANAGE);
    String email = canonicalEmail(request.getEmail());
    if (users.existsByEmail(email)) throw BusinessException.userAlreadyExists("email", email);
    validateName(request.getFirstName());
    validateName(request.getLastName());
    var user = User.create(email, request.getFirstName().strip(), request.getLastName().strip());
    updatePhone(user, request.getPhone());
    return response(
        users.createProfile(email, user.getFirstName(), user.getLastName(), user.getPhone()),
        false);
  }

  @Transactional(readOnly = true)
  public UserResponse getCurrentUser() {
    return response(activeActor(), true);
  }

  @Transactional(readOnly = true)
  public UserResponse getUser(UUID id) {
    platform(Permissions.Platform.USER_READ);
    return response(find(id), false);
  }

  @Transactional(readOnly = true)
  public UserResponse getUserByEmail(String email) {
    platform(Permissions.Platform.USER_READ);
    return response(
        users
            .findByEmail(canonicalEmail(email))
            .orElseThrow(() -> BusinessException.userNotFoundByEmail(email)),
        false);
  }

  @Transactional(readOnly = true)
  public List<UserResponse> getActiveUsers() {
    platform(Permissions.Platform.USER_READ);
    return boundedUserList("ACTIVE", null);
  }

  @Transactional(readOnly = true)
  public List<UserResponse> getUsersByRoleCode(String role) {
    platform(Permissions.Platform.USER_READ);
    return boundedUserList(null, role);
  }

  private List<UserResponse> boundedUserList(String status, String role) {
    var page = users.findPage(status, role, null, null, UserQueryService.MAX_LIMIT + 1);
    if (page.size() > UserQueryService.MAX_LIMIT)
      throw BusinessException.validationError("Use the paginated users query for this result");
    var rolesByUser = roles.findByUserIds(page.stream().map(User::getId).toList());
    return page.stream()
        .map(u -> toResponse(u, rolesByUser.getOrDefault(u.getId(), List.of()), null))
        .toList();
  }

  @Transactional
  public UserResponse updateCurrentUser(UpdateMeRequest request) {
    if (ExecutionContexts.require().scope() != Scope.IDENTITY)
      throw new AccessDeniedException("Identity scope required");
    var user =
        requireActive(
            users
                .findByIdForUpdate(principal().getUserId())
                .orElseThrow(() -> new AccessDeniedException("Identity unavailable")));
    updateProfile(user, request.getFirstName(), request.getLastName(), request.getPhone());
    return response(saveProfile(user), true);
  }

  @Transactional
  public UserResponse updateUser(UUID id, UpdateUserRequest request) {
    platform(Permissions.Platform.USER_MANAGE);
    var user = users.findByIdForUpdate(id).orElseThrow(() -> BusinessException.userNotFound(id));
    if (request.getEmail() != null && !canonicalEmail(request.getEmail()).equals(user.getEmail()))
      throw BusinessException.validationError("Email changes require a separate verification flow");
    updateProfile(user, request.getFirstName(), request.getLastName(), request.getPhone());
    return response(saveProfile(user), false);
  }

  private User saveProfile(User user) {
    return users.updateProfile(
        user.getId(), user.getFirstName(), user.getLastName(), user.getPhone());
  }

  @Transactional
  public UserResponse blockUser(UUID id) {
    var user = managed(id);
    return response(users.changeStatus(user.getId(), "BLOCKED"), false);
  }

  @Transactional
  public UserResponse activateUser(UUID id) {
    var user = managed(id);
    return response(users.changeStatus(user.getId(), "ACTIVE"), false);
  }

  @Transactional
  public UserResponse deleteUser(UUID id) {
    var user = managed(id);
    return response(users.changeStatus(user.getId(), "DELETED"), false);
  }

  private User managed(UUID id) {
    platform(Permissions.Platform.USER_MANAGE);
    if (id.equals(principal().getUserId()))
      throw BusinessException.validationError("Self administration is unavailable");
    var user = users.findByIdForUpdate(id).orElseThrow(() -> BusinessException.userNotFound(id));
    if (user.isDeleted()) throw BusinessException.userDeleted(id);
    return user;
  }

  private void updateProfile(User user, String first, String last, String phone) {
    if (first != null) {
      validateName(first);
      user.setFirstName(first.strip());
    }
    if (last != null) {
      validateName(last);
      user.setLastName(last.strip());
    }
    updatePhone(user, phone);
  }

  private void updatePhone(User user, String phone) {
    if (phone == null) return;
    if (!phone.matches("^\\+?[0-9\\-\\s]{10,20}$"))
      throw BusinessException.validationError(MSG_INVALID_PHONE);
    if (!phone.equals(user.getPhone()) && users.existsByPhone(phone))
      throw BusinessException.userAlreadyExists("phone", phone);
    user.setPhone(phone);
  }

  public static void validateName(String value) {
    if (value == null || value.strip().length() < 2 || value.strip().length() > 100)
      throw BusinessException.validationError(MSG_INVALID_NAME);
  }

  public static String canonicalEmail(String value) {
    String email = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    if (email.length() > 255 || !email.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$"))
      throw BusinessException.validationError(MSG_INVALID_EMAIL);
    return email;
  }

  @Transactional(readOnly = true)
  public void requirePlatform(String permission) {
    platform(permission);
  }

  private void platform(String permission) {
    ExecutionContexts.require(Scope.PLATFORM, permission);
    var user = activeActor();
    if (roles.findByUserId(user.getId()).stream()
        .noneMatch(r -> r.permissions().contains(permission)))
      throw new AccessDeniedException("Platform access denied");
  }

  private User activeActor() {
    return requireActive(find(principal().getUserId()));
  }

  private User requireActive(User user) {
    if (!user.isActive() || user.getAuthVersion() != principal().getAuthVersion())
      throw new AccessDeniedException("Identity unavailable");
    return user;
  }

  private AppUserDetails principal() {
    var auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null
        || !auth.isAuthenticated()
        || !(auth.getPrincipal() instanceof AppUserDetails p))
      throw new AccessDeniedException("Sign in required");
    return p;
  }

  private User find(UUID id) {
    return users.findById(id).orElseThrow(() -> BusinessException.userNotFound(id));
  }

  private UserResponse response(User user, boolean self) {
    var platformRoles = roles.findByUserId(user.getId());
    var entity = self ? userEntities.findByUsername(user.getEmail()) : null;
    Boolean hasPasskey =
        self ? entity != null && !userCredentials.findByUserId(entity.getId()).isEmpty() : null;
    return toResponse(user, platformRoles, hasPasskey);
  }

  static UserResponse toResponse(User user, List<PlatformRole> platformRoles, Boolean hasPasskey) {
    return UserResponse.fromDomain(
        user,
        platformRoles,
        platformRoles.stream().flatMap(r -> r.permissions().stream()).distinct().sorted().toList(),
        hasPasskey);
  }
}
