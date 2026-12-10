package com.safostudio.payment.user.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.safostudio.payment.shared.security.AppUserDetails;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.webauthn.api.PublicKeyCredentialCreationOptions;

class RecentPasskeyAuthenticationTest {
  private static final Instant NOW = Instant.parse("2026-12-10T10:00:00Z");
  private final UUID user = UUID.randomUUID();

  @AfterEach
  void clearSecurityContext() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void recentAuthenticationExpiresAtTheTenMinuteBoundary() {
    assertTrue(RecentAuthentication.isRecent(NOW.minusSeconds(599), NOW));
    assertFalse(RecentAuthentication.isRecent(NOW.minusSeconds(600), NOW));
    assertFalse(RecentAuthentication.isRecent(NOW.plusSeconds(1), NOW));
    assertFalse(RecentAuthentication.isRecent(null, NOW));
  }

  @Test
  void staleSessionCannotStartOrFinishEnrollmentOrRevokeAPasskey() throws Exception {
    authenticate(user, 1, Instant.now().minusSeconds(601));
    var filter = new WebAuthnCredentialChangeFilter();
    assertRequiresReauthentication(filter, "POST", "/webauthn/register/options");
    assertRequiresReauthentication(filter, "POST", "/webauthn/register");
    assertRequiresReauthentication(filter, "DELETE", "/webauthn/credentials/test-id");
  }

  @Test
  void enrollmentChallengeIsBoundToTheSignInAndCanOnlyBeClaimedOnce() {
    var request = new MockHttpServletRequest();
    var response = new MockHttpServletResponse();
    var repository = new PasskeyCreationOptions(Clock.fixed(NOW, ZoneOffset.UTC));
    var options = mock(PublicKeyCredentialCreationOptions.class);
    authenticate(user, 1, NOW);
    repository.save(request, response, options);

    authenticate(UUID.randomUUID(), 1, NOW);
    assertNull(repository.load(request));
    authenticate(user, 2, NOW);
    assertNull(repository.load(request));
    authenticate(user, 1, NOW.plusSeconds(1));
    assertNull(repository.load(request));
    authenticate(user, 1, NOW);
    assertSame(options, repository.load(request));
    assertNull(repository.load(request));

    repository.save(request, response, options);
    var later = new PasskeyCreationOptions(Clock.fixed(NOW.plusSeconds(300), ZoneOffset.UTC));
    assertNull(later.load(request));
  }

  private static void assertRequiresReauthentication(
      WebAuthnCredentialChangeFilter filter, String method, String path) throws Exception {
    var response = new MockHttpServletResponse();
    var request = new MockHttpServletRequest(method, path);
    filter.doFilter(
        request,
        response,
        (req, res) -> org.junit.jupiter.api.Assertions.fail("Credential handler must not run"));
    assertEquals(403, response.getStatus());
    assertEquals("1", response.getHeader(RecentAuthentication.REQUIRED_HEADER));
  }

  private static void authenticate(UUID id, long version, Instant signedInAt) {
    var principal =
        new AppUserDetails(id, id + "@example.test", null, true, List.of(), version, signedInAt);
    SecurityContextHolder.getContext()
        .setAuthentication(
            UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
  }
}
