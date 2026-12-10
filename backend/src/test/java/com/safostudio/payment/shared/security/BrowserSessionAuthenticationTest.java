package com.safostudio.payment.shared.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.session.SessionAuthenticationException;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;

class BrowserSessionAuthenticationTest {
  private static final Instant SIGN_IN = Instant.parse("2026-12-10T08:00:00Z");
  private static final Duration MAX_AGE = Duration.ofHours(12);
  private static final String EMAIL = "member@session.example";

  private final UUID user = UUID.randomUUID();
  private final HttpSessionCsrfTokenRepository csrf = new HttpSessionCsrfTokenRepository();
  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final MockHttpServletResponse response = new MockHttpServletResponse();

  @AfterEach
  void clearAuthentication() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void sessionStrategyRotatesAnExistingIdAndStoresOnlyIdentityMetadata() {
    var principal = identity(user, true, 5);
    var preLogin = request.getSession().getId();
    request.setRequestedSessionId(preLogin);
    request.setRequestedSessionIdValid(true);
    csrf.saveToken(csrf.generateToken(request), request, response);
    var strategy = new BrowserSessionAuthenticationStrategy(email -> principal, csrf);

    strategy.onAuthentication(passkeyIdentity(), request, response);

    assertNotEquals(preLogin, request.getSession(false).getId());
    assertNull(csrf.loadToken(request));
    var stamp =
        (AppUserDetails)
            request
                .getSession(false)
                .getAttribute(BrowserSessionAuthenticationStrategy.SESSION_IDENTITY);
    assertEquals(user, stamp.getUserId());
    assertEquals(5, stamp.getAuthVersion());
    assertEquals(SIGN_IN, stamp.getAuthenticatedAt());
    assertNull(stamp.getPassword());
  }

  @Test
  void disabledIdentityCannotEstablishAPasskeySession() {
    var preLogin = request.getSession().getId();
    var strategy =
        new BrowserSessionAuthenticationStrategy(email -> identity(user, false, 5), csrf);

    assertThrows(
        SessionAuthenticationException.class,
        () -> strategy.onAuthentication(passkeyIdentity(), request, response));

    assertEquals(preLogin, request.getSession(false).getId());
    assertNull(
        request
            .getSession(false)
            .getAttribute(BrowserSessionAuthenticationStrategy.SESSION_IDENTITY));
  }

  @Test
  void refreshingAuthorizationPreservesTheOriginalSessionLifetime() throws Exception {
    establish();
    filter(identity(user, true, 5), SIGN_IN.plusSeconds(5))
        .doFilter(
            request,
            response,
            (req, res) -> {
              var principal =
                  (AppUserDetails)
                      SecurityContextHolder.getContext().getAuthentication().getPrincipal();
              assertEquals(SIGN_IN, principal.getAuthenticatedAt());
              assertNull(principal.getPassword());
            });
    var session = (MockHttpSession) request.getSession(false);

    filter(identity(user, true, 5), SIGN_IN.plus(MAX_AGE))
        .doFilter(
            request,
            response,
            (req, res) -> assertNull(SecurityContextHolder.getContext().getAuthentication()));

    assertTrue(session.isInvalid());
  }

  @Test
  void revocationInvalidatesTheSessionBeforeAProtectedHandler() throws Exception {
    establish();
    var session = (MockHttpSession) request.getSession(false);

    filter(identity(user, true, 6), SIGN_IN.plusSeconds(5))
        .doFilter(
            request,
            response,
            (req, res) -> assertNull(SecurityContextHolder.getContext().getAuthentication()));

    assertTrue(session.isInvalid());
  }

  private AppUserDetailsNormalizingFilter filter(AppUserDetails fresh, Instant now) {
    return new AppUserDetailsNormalizingFilter(
        email -> fresh, Clock.fixed(now, ZoneOffset.UTC), MAX_AGE);
  }

  private void establish() {
    var authentication = passkeyIdentity();
    new BrowserSessionAuthenticationStrategy(email -> identity(user, true, 5), csrf)
        .onAuthentication(authentication, request, response);
    SecurityContextHolder.getContext().setAuthentication(authentication);
  }

  private static UsernamePasswordAuthenticationToken passkeyIdentity() {
    return UsernamePasswordAuthenticationToken.authenticated(EMAIL, null, List.of());
  }

  private static AppUserDetails identity(UUID id, boolean enabled, long version) {
    return new AppUserDetails(id, EMAIL, "stored-hash", enabled, List.of(), version, SIGN_IN);
  }
}
