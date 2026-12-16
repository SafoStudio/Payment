package com.safostudio.payment.user.auth;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.user.auth.api.IdentityController;
import com.safostudio.payment.user.auth.dto.LoginRequest;
import com.safostudio.payment.user.auth.dto.RegisterRequest;
import com.safostudio.payment.user.auth.service.IdentityTokenService;
import com.safostudio.payment.user.domain.User;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

class IdentityCredentialsTest {
  @Test
  void malformedResetTokenIsRejectedBeforePasswordHashing() {
    var jdbc = mock(JdbcTemplate.class);
    var passwords = mock(PasswordEncoder.class);
    var service = new IdentityTokenService(jdbc, passwords, Clock.systemUTC());
    assertThrows(BusinessException.class, () -> service.reset("short", "valid-password"));
    verifyNoInteractions(jdbc, passwords);
  }

  @Test
  void credentialsAreExcludedFromDiagnosticStrings() {
    String secret = "sensitive-test-value";
    for (var value :
        List.of(
            new LoginRequest("user@example.com", secret),
            new RegisterRequest("user@example.com", "First", "Last", secret),
            new IdentityController.ResetRequest(secret, secret),
            new IdentityController.TokenRequest(secret),
            User.builder().passwordHash(secret).build())) {
      assertFalse(value.toString().contains(secret));
    }
  }
}
