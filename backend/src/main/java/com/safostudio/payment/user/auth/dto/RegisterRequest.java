package com.safostudio.payment.user.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class RegisterRequest {

  @NotBlank(message = "Email is required")
  @Email(message = "Invalid email format")
  @Size(max = 255)
  private String email;

  @NotBlank(message = "First name is required")
  @Size(min = 2, max = 100)
  private String firstName;

  @NotBlank(message = "Last name is required")
  @Size(min = 2, max = 100)
  private String lastName;

  @NotBlank(message = "Password is required")
  @Size(min = 8, message = "Password must be at least 8 characters")
  @lombok.ToString.Exclude
  private String password;
}
