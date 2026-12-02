package com.safostudio.payment.user.auth.api;

import com.safostudio.payment.user.auth.DatabaseUserDetailsService;
import com.safostudio.payment.user.auth.dto.RegisterRequest;
import com.safostudio.payment.user.auth.service.RegistrationService;
import com.safostudio.payment.user.auth.service.SessionAuthenticationService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/auth")
@RequiredArgsConstructor
public class RegistrationController {
  private final RegistrationService registration;
  private final DatabaseUserDetailsService users;
  private final SessionAuthenticationService sessions;
  private final IdentityRequestLimiter limiter;

  @PostMapping("/register")
  public ResponseEntity<Map<String, Object>> register(
      @Valid @RequestBody RegisterRequest request,
      HttpServletRequest http,
      HttpServletResponse response) {
    limiter.check("register:" + http.getRemoteAddr(), 20);
    var user = registration.register(request);
    var principal = users.loadUserByUsername(user.getEmail());
    sessions.establish(
        UsernamePasswordAuthenticationToken.authenticated(
            principal, null, principal.getAuthorities()),
        http,
        response);
    return ResponseEntity.status(201)
        .body(Map.of("userId", user.getId(), "email", user.getEmail(), "emailVerified", false));
  }
}
