package com.safostudio.payment.user.auth;

import com.safostudio.payment.shared.security.AppUserDetails;
import com.safostudio.payment.user.auth.api.IdentityRequestLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/** Counts browser requests before Spring MVC decodes the body. */
final class BrowserRequestLimitsFilter extends OncePerRequestFilter {
  private static final int KIB = 1024;
  private static final PathPatternRequestMatcher.Builder PATHS =
      PathPatternRequestMatcher.withDefaults();
  private static final RequestMatcher GRAPHQL = PATHS.matcher(HttpMethod.POST, "/graphql");
  private static final RequestMatcher AUTH = PATHS.matcher(HttpMethod.POST, "/auth/**");
  private static final RequestMatcher PASSKEY_LOGIN =
      new OrRequestMatcher(
          PATHS.matcher(HttpMethod.POST, "/webauthn/authenticate/options"),
          PATHS.matcher(HttpMethod.POST, "/login/webauthn"));
  private static final RequestMatcher WEBAUTHN =
      new OrRequestMatcher(PATHS.matcher(HttpMethod.POST, "/webauthn/**"), PASSKEY_LOGIN);

  private final IdentityRequestLimiter limiter;

  BrowserRequestLimitsFilter(IdentityRequestLimiter limiter) {
    this.limiter = limiter;
  }

  static int maxBody(HttpServletRequest request) {
    if (GRAPHQL.matches(request)) return 64 * KIB;
    if (AUTH.matches(request)) return 16 * KIB;
    if (WEBAUTHN.matches(request)) return 128 * KIB;
    return 0;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    try {
      if (GRAPHQL.matches(request)) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AppUserDetails user) {
          limiter.check("graphql-user:" + user.getUserId(), 180, Duration.ofMinutes(1));
        } else {
          limiter.check("graphql-ip:" + request.getRemoteAddr(), 60, Duration.ofMinutes(1));
        }
      } else if (PASSKEY_LOGIN.matches(request)) {
        limiter.check("passkey-login:" + request.getRemoteAddr(), 60);
      }
    } catch (IdentityRequestLimiter.RateLimited limited) {
      response.setHeader(
          HttpHeaders.RETRY_AFTER, limited.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
      reject(response, 429, "RATE_LIMITED");
      return;
    }
    chain.doFilter(request, response);
  }

  static void reject(HttpServletResponse response, int status, String code) throws IOException {
    response.setStatus(status);
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    response.setContentType("application/json");
    response.getWriter().write("{\"code\":\"" + code + "\"}");
  }
}
