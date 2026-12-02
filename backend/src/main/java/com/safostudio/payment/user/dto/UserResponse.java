package com.safostudio.payment.user.dto;

import com.safostudio.payment.user.domain.PlatformRole;
import com.safostudio.payment.user.domain.User;
import com.safostudio.payment.user.domain.UserStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.Builder;
import lombok.Value;

@Value
@Builder
public class UserResponse {
  UUID id;
  String email;
  String phone;
  String firstName;
  String lastName;
  String fullName;
  List<PlatformRole> platformRoles;
  boolean emailVerified;
  List<String> permissions;
  Boolean hasPasskey;
  UserStatus status;
  Instant createdAt;
  Instant updatedAt;

  public static UserResponse fromDomain(
      User user, List<PlatformRole> roleCodes, List<String> permissionCodes, Boolean hasPasskey) {
    return UserResponse.builder()
        .id(user.getId())
        .email(user.getEmail())
        .phone(user.getPhone())
        .firstName(user.getFirstName())
        .lastName(user.getLastName())
        .fullName(user.getFirstName() + " " + user.getLastName())
        .platformRoles(roleCodes)
        .emailVerified(user.getEmailVerifiedAt() != null)
        .permissions(permissionCodes)
        .hasPasskey(hasPasskey)
        .status(user.getStatus())
        .createdAt(user.getCreatedAt())
        .updatedAt(user.getUpdatedAt())
        .build();
  }
}
