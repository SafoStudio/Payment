package com.safostudio.payment.user.domain;

import java.time.Instant;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table("users")
public class User {

  @Id private UUID id;

  private String email;

  @lombok.ToString.Exclude private String passwordHash;

  private String phone;

  private String firstName;

  private String lastName;

  private UserStatus status;

  private Instant emailVerifiedAt;

  private long authVersion;

  private Instant createdAt;

  private Instant updatedAt;

  public static User create(String email, String firstName, String lastName) {
    return User.builder()
        .id(null)
        .email(email)
        .firstName(firstName)
        .lastName(lastName)
        .status(UserStatus.ACTIVE)
        .createdAt(Instant.now())
        .updatedAt(Instant.now())
        .build();
  }

  public void block() {
    if (this.status == UserStatus.ACTIVE) {
      this.status = UserStatus.BLOCKED;
      this.authVersion++;
    }
  }

  public void activate() {
    if (this.status == UserStatus.BLOCKED) {
      this.status = UserStatus.ACTIVE;
    }
  }

  public void delete() {
    this.status = UserStatus.DELETED;
    this.authVersion++;
  }

  public boolean isActive() {
    return status == UserStatus.ACTIVE;
  }

  public boolean isBlocked() {
    return status == UserStatus.BLOCKED;
  }

  public boolean isDeleted() {
    return status == UserStatus.DELETED;
  }

  public void updateEmail(String email) {
    this.email = email;
  }

  public void updatePasswordHash(String passwordHash) {
    this.passwordHash = passwordHash;
  }

  public void updatePhone(String phone) {
    this.phone = phone;
  }

  public void updateName(String firstName, String lastName) {
    this.firstName = firstName;
    this.lastName = lastName;
  }
}
