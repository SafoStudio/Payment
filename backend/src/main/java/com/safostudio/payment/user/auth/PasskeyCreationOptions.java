package com.safostudio.payment.user.auth;

import com.safostudio.payment.shared.security.AppUserDetails;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.webauthn.api.PublicKeyCredentialCreationOptions;
import org.springframework.security.web.webauthn.registration.PublicKeyCredentialCreationOptionsRepository;

final class PasskeyCreationOptions implements PublicKeyCredentialCreationOptionsRepository {
  private static final String ATTRIBUTE = PasskeyCreationOptions.class.getName();
  private static final Duration CHALLENGE_AGE = Duration.ofMinutes(5);
  private final Clock clock;

  PasskeyCreationOptions(Clock clock) {
    this.clock = clock;
  }

  @Override
  public void save(
      HttpServletRequest request,
      HttpServletResponse response,
      @Nullable PublicKeyCredentialCreationOptions options) {
    // load claims the challenge once. The framework's subsequent clear must leave newer options
    // alone.
    if (options == null) return;
    var user = currentUser();
    if (user == null) return;
    request
        .getSession()
        .setAttribute(
            ATTRIBUTE,
            new Challenge(
                options,
                user.getUserId(),
                user.getAuthVersion(),
                user.getAuthenticatedAt(),
                clock.instant().plus(CHALLENGE_AGE),
                new AtomicBoolean()));
  }

  @Override
  public @Nullable PublicKeyCredentialCreationOptions load(HttpServletRequest request) {
    var user = currentUser();
    var session = request.getSession(false);
    if (user == null || session == null) return null;
    if (!(session.getAttribute(ATTRIBUTE) instanceof Challenge challenge)
        || !challenge.userId().equals(user.getUserId())
        || challenge.authVersion() != user.getAuthVersion()
        || !challenge.signedInAt().equals(user.getAuthenticatedAt())
        || !clock.instant().isBefore(challenge.expiresAt())
        || !challenge.used().compareAndSet(false, true)) return null;
    return challenge.options();
  }

  private static @Nullable AppUserDetails currentUser() {
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    return authentication != null
            && authentication.isAuthenticated()
            && authentication.getPrincipal() instanceof AppUserDetails user
        ? user
        : null;
  }

  private record Challenge(
      PublicKeyCredentialCreationOptions options,
      UUID userId,
      long authVersion,
      Instant signedInAt,
      Instant expiresAt,
      AtomicBoolean used) {}
}
