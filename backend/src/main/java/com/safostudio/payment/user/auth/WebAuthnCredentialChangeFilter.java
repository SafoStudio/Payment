package com.safostudio.payment.user.auth;

import com.safostudio.payment.shared.security.AppUserDetails;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

final class WebAuthnCredentialChangeFilter extends OncePerRequestFilter {
  private static final PathPatternRequestMatcher.Builder PATHS =
      PathPatternRequestMatcher.withDefaults();
  static final RequestMatcher ENROLLMENT =
      new OrRequestMatcher(
          PATHS.matcher(HttpMethod.POST, "/webauthn/register/options"),
          PATHS.matcher(HttpMethod.POST, "/webauthn/register"));
  private static final RequestMatcher CHANGES =
      new OrRequestMatcher(
          ENROLLMENT,
          PATHS.matcher(HttpMethod.DELETE, "/webauthn/credentials/{credentialId}"));

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !CHANGES.matches(request);
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null
        || !authentication.isAuthenticated()
        || !(authentication.getPrincipal() instanceof AppUserDetails user)) {
      response.setStatus(HttpStatus.UNAUTHORIZED.value());
      return;
    }
    if (!RecentAuthentication.isRecent(user.getAuthenticatedAt(), Instant.now())) {
      RecentAuthentication.reject(response);
      return;
    }
    chain.doFilter(request, response);
  }
}
