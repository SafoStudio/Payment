package com.safostudio.payment.user.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import com.safostudio.payment.shared.security.AppUserDetails;
import com.safostudio.payment.user.auth.api.IdentityRequestLimiter;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class BrowserRequestLimitsFilterTest {
  @AfterEach
  void clearAuthentication() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void graphQlLimitsUseTheAuthenticatedUserAcrossAddressesAndKeepGuestsSeparate() throws Exception {
    var limits = new IdentityRequestLimiter();
    var userId = UUID.randomUUID();
    for (int i = 0; i < 180; i++)
      limits.check("graphql-user:" + userId, 180, Duration.ofMinutes(1));
    var user =
        new AppUserDetails(userId, "member@example.test", null, true, List.of(), 0, Instant.now());
    SecurityContextHolder.getContext()
        .setAuthentication(
            UsernamePasswordAuthenticationToken.authenticated(user, null, List.of()));
    var filter = new BrowserRequestLimitsFilter(limits);

    var throttled = new MockHttpServletResponse();
    filter.doFilter(
        new MockHttpServletRequest("POST", "/graphql"),
        throttled,
        (request, response) -> fail("A throttled request must stop before decoding"));
    assertEquals(429, throttled.getStatus());

    clearAuthentication();
    var guest = new MockHttpServletResponse();
    filter.doFilter(
        new MockHttpServletRequest("POST", "/graphql"),
        guest,
        (request, response) -> response.getWriter().write("guest"));
    assertEquals("guest", guest.getContentAsString());
  }
}
