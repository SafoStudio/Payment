package com.safostudio.payment.user.auth.api;

import com.safostudio.payment.shared.security.AppUserDetails;
import com.safostudio.payment.user.auth.service.IdentityMailService;
import com.safostudio.payment.user.auth.service.IdentityTokenService;
import com.safostudio.payment.user.auth.service.IdentityTokenService.Purpose;
import com.safostudio.payment.user.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/auth")
@RequiredArgsConstructor
public class IdentityController {
  public record TokenRequest(@NotBlank String token) {
    @Override
    public String toString() {
      return "TokenRequest[REDACTED]";
    }
  }

  public record EmailRequest(@NotBlank @Email String email) {}

  public record ResetRequest(@NotBlank String token, @NotBlank String password) {
    @Override
    public String toString() {
      return "ResetRequest[REDACTED]";
    }
  }

  private final IdentityTokenService tokens;
  private final IdentityMailService mail;
  private final IdentityRequestLimiter limiter;

  @PostMapping("/request-email-verification")
  public ResponseEntity<?> requestVerification(Authentication auth, HttpServletRequest http) {
    if (auth == null || !(auth.getPrincipal() instanceof AppUserDetails user))
      throw new AccessDeniedException("Sign in required");
    limit(http, user.getUsername());
    mail.requireConfigured();
    tokens.issue(user.getUsername(), Purpose.VERIFY_EMAIL).ifPresent(mail::send);
    return accepted();
  }

  @PostMapping("/verify-email")
  public Map<String, Boolean> verify(
      @Valid @RequestBody TokenRequest request, HttpServletRequest http) {
    limiter.check("consume:" + http.getRemoteAddr(), 30);
    tokens.verify(request.token());
    return Map.of("verified", true);
  }

  @PostMapping("/request-password-reset")
  public ResponseEntity<?> requestReset(
      @Valid @RequestBody EmailRequest request, HttpServletRequest http) {
    String email = UserService.canonicalEmail(request.email());
    limit(http, email);
    mail.requireConfigured();
    tokens.issue(email, Purpose.RESET_PASSWORD).ifPresent(mail::send);
    return accepted();
  }

  @PostMapping("/reset-password")
  public Map<String, Boolean> reset(
      @Valid @RequestBody ResetRequest request, HttpServletRequest http) {
    limiter.check("consume:" + http.getRemoteAddr(), 30);
    tokens.reset(request.token(), request.password());
    return Map.of("reset", true);
  }

  private void limit(HttpServletRequest http, String email) {
    limiter.check("mail-ip:" + http.getRemoteAddr(), 30);
    limiter.check(
        "mail-identity:" + com.safostudio.payment.shared.security.SecureTokens.hash(email), 5);
  }

  private ResponseEntity<?> accepted() {
    return ResponseEntity.accepted()
        .body(Map.of("message", "If eligible, a link has been sent. Check your email."));
  }
}
