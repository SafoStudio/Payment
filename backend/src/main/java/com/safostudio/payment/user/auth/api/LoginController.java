package com.safostudio.payment.user.auth.api;

import com.safostudio.payment.organization.service.OrganizationAuthorization;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.SecureTokens;
import com.safostudio.payment.user.auth.dto.LoginRequest;
import com.safostudio.payment.user.auth.service.SessionAuthenticationService;
import com.safostudio.payment.user.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/auth")
@RequiredArgsConstructor
public class LoginController {
  private final AuthenticationManager authenticationManager;
  private final SessionAuthenticationService sessions;
  private final UserService users;
  private final IdentityRequestLimiter limiter;
  private final OrganizationAuthorization authorization;
  private final ExecutionTransactions transactions;

  @PostMapping("/login")
  public ResponseEntity<?> login(
      @Valid @RequestBody LoginRequest request,
      HttpServletRequest http,
      HttpServletResponse response) {
    limiter.check("login:" + http.getRemoteAddr(), 30);
    String email = UserService.canonicalEmail(request.getEmail());
    limiter.check("login-identity:" + SecureTokens.hash(email), 20);
    try {
      if (request.getPassword().getBytes(StandardCharsets.UTF_8).length > 72)
        return ResponseEntity.status(401).body(Map.of("error", "Invalid email or password"));
      var authentication =
          authenticationManager.authenticate(
              UsernamePasswordAuthenticationToken.unauthenticated(
                  email, request.getPassword()));
      sessions.establish(authentication, http, response);
      var execution =
          authorization.resolve(null, Environment.SANDBOX, false, UUID.randomUUID().toString());
      return ResponseEntity.ok(transactions.read(execution, users::getCurrentUser));
    } catch (AuthenticationException invalid) {
      return ResponseEntity.status(401).body(Map.of("error", "Invalid email or password"));
    }
  }
}
