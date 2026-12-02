package com.safostudio.payment.user.auth.service;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.user.auth.dto.RegisterRequest;
import com.safostudio.payment.user.domain.User;
import com.safostudio.payment.user.repository.UserRepository;
import com.safostudio.payment.user.service.UserService;
import java.nio.charset.StandardCharsets;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class RegistrationService {
  private final UserRepository users;
  private final PasswordEncoder passwords;

  @Transactional
  public User register(RegisterRequest request) {
    String email = UserService.canonicalEmail(request.getEmail());
    UserService.validateName(request.getFirstName());
    UserService.validateName(request.getLastName());
    validatePassword(request.getPassword());
    if (users.existsByEmail(email)) throw BusinessException.userAlreadyExists("email", email);
    var user = User.create(email, request.getFirstName().strip(), request.getLastName().strip());
    user.setPasswordHash(passwords.encode(request.getPassword()));
    return users.register(
        user.getEmail(), user.getFirstName(), user.getLastName(), user.getPasswordHash());
  }

  public static void validatePassword(String password) {
    if (password == null
        || password.length() < 8
        || password.getBytes(StandardCharsets.UTF_8).length > 72)
      throw BusinessException.validationError(
          "Password must contain at least 8 characters and at most 72 UTF-8 bytes");
  }
}
