package com.safostudio.payment.merchant.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.safostudio.payment.merchant.domain.ApiKeyToken;
import com.safostudio.payment.merchant.service.ApiKeyAuthentication;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.user.auth.api.IdentityRequestLimiter;
import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.CannotCreateTransactionException;

class ApiKeyFilterTest {
  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void
      databaseTransactionFailureAndRateLimitReturnTheirOwnJsonErrorsWithoutDispatchingOrLeakingTheCredential()
          throws Exception {
    var keys = mock(ApiKeyAuthentication.class);
    var token = ApiKeyToken.generate();
    var filter = new ApiKeyFilter(keys, new IdentityRequestLimiter());
    when(keys.authenticate(eq(token.secret()), anyString()))
        .thenThrow(new CannotCreateTransactionException("Database unavailable"));
    var request = request(token.secret());
    var response = new MockHttpServletResponse();
    filter.doFilter(
        request,
        response,
        (r, s) -> {
          throw new AssertionError("Unavailable auth cannot dispatch");
        });
    assertEquals(503, response.getStatus());
    assertTrue(response.getContentAsString().contains("TEMPORARILY_UNAVAILABLE"));
    assertFalse(response.getContentAsString().contains(token.secret()));
    assertFalse(response.getContentAsString().contains("Database unavailable"));
    assertEquals("no-store", response.getHeader("Cache-Control"));
    UUID.fromString(response.getHeader("X-Request-Id"));
    doThrow(new ApiKeyAuthentication.RateLimited())
        .when(keys)
        .authenticate(eq(token.secret()), anyString());
    var limited = new MockHttpServletResponse();
    filter.doFilter(
        request(token.secret()),
        limited,
        (r, s) -> {
          throw new AssertionError("Rate-limited auth cannot dispatch");
        });
    assertEquals(429, limited.getStatus());
    assertEquals("60", limited.getHeader("Retry-After"));
  }

  @Test
  void machinePrincipalIsClearedEvenWhenTheHttpConnectionFailsAfterAuthentication()
      throws Exception {
    var keys = mock(ApiKeyAuthentication.class);
    var token = ApiKeyToken.generate();
    var context =
        new ExecutionContext(
            ExecutionContext.Scope.ORGANIZATION,
            ExecutionContext.Actor.API_KEY,
            token.id(),
            null,
            0,
            UUID.randomUUID(),
            null,
            ExecutionContext.Environment.SANDBOX,
            Set.of("org:payment:read"),
            0,
            "test",
            null,
            null,
            null,
            null,
            null);
    when(keys.authenticate(eq(token.secret()), anyString())).thenReturn(context);
    assertThrows(
        IOException.class,
        () ->
            new ApiKeyFilter(keys, new IdentityRequestLimiter())
                .doFilter(
                    request(token.secret()),
                    new MockHttpServletResponse(),
                    (r, s) -> {
                      assertEquals(
                          context,
                          SecurityContextHolder.getContext().getAuthentication().getPrincipal());
                      throw new IOException("Client disconnected");
                    }));
    assertNull(SecurityContextHolder.getContext().getAuthentication());
  }

  @Test
  void exhaustedAddressDoesNotReachApiKeyAuthentication() throws Exception {
    var keys = mock(ApiKeyAuthentication.class);
    var limiter = new IdentityRequestLimiter();
    var request = request(ApiKeyToken.generate().secret());
    for (int i = 0; i < 600; i++)
      limiter.check("merchant-api-ip:" + request.getRemoteAddr(), 600, Duration.ofMinutes(1));
    var response = new MockHttpServletResponse();

    new ApiKeyFilter(keys, limiter)
        .doFilter(
            request,
            response,
            (r, s) -> {
              throw new AssertionError("Request was dispatched");
            });

    assertEquals(429, response.getStatus());
    assertTrue(response.getContentAsString().contains("RATE_LIMITED"));
    verifyNoInteractions(keys);
  }

  private MockHttpServletRequest request(String secret) {
    var request = new MockHttpServletRequest("GET", "/api/v1/payments/" + UUID.randomUUID());
    request.addHeader("Authorization", "Bearer " + secret);
    return request;
  }
}
