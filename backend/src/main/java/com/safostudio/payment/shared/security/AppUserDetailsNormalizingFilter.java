package com.safostudio.payment.shared.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.web.filter.OncePerRequestFilter;

/** Reload global authorization every request; organization roles never enter the session. */
public class AppUserDetailsNormalizingFilter extends OncePerRequestFilter {
  private final UserDetailsService users;
  private final Clock clock;
  private final Duration maxAge;

  public AppUserDetailsNormalizingFilter(
      UserDetailsService users, Clock clock, Duration maxAge) {
    if (maxAge.isZero() || maxAge.isNegative())
      throw new IllegalArgumentException("Session max age must be positive");
    this.users = users;
    this.clock = clock;
    this.maxAge = maxAge;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    var auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken)) {
      var savedIdentity = readSessionIdentity(request);
      if (!(savedIdentity instanceof AppUserDetails previous)
          || !clock.instant().isBefore(previous.getAuthenticatedAt().plus(maxAge))) {
        invalidate(request);
      } else {
        try {
          var fresh = (AppUserDetails) users.loadUserByUsername(auth.getName());
          if (!fresh.isEnabled()
              || !previous.getUserId().equals(fresh.getUserId())
              || previous.getAuthVersion() != fresh.getAuthVersion()) {
            invalidate(request);
          } else {
            var principal = fresh.forSession(previous.getAuthenticatedAt());
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(
                    principal, null, principal.getAuthorities()));
            SecurityContextHolder.setContext(context);
          }
        } catch (UsernameNotFoundException ignored) {
          invalidate(request);
        }
      }
    }
    chain.doFilter(request, response);
  }

  private Object readSessionIdentity(HttpServletRequest request) {
    var session = request.getSession(false);
    if (session == null) return null;
    try {
      return session.getAttribute(BrowserSessionAuthenticationStrategy.SESSION_IDENTITY);
    } catch (IllegalStateException alreadyInvalidated) {
      return null;
    }
  }

  private void invalidate(HttpServletRequest request) {
    SecurityContextHolder.clearContext();
    var session = request.getSession(false);
    if (session != null) {
      try {
        session.invalidate();
      } catch (IllegalStateException alreadyInvalidated) {
        // A parallel request already closed the session.
      }
    }
  }
}
