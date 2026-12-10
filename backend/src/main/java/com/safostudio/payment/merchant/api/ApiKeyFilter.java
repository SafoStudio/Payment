package com.safostudio.payment.merchant.api;

import com.safostudio.payment.merchant.service.ApiKeyAuthentication;
import com.safostudio.payment.shared.security.RequestCorrelation;
import com.safostudio.payment.user.auth.api.IdentityRequestLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.UUID;
import org.jspecify.annotations.NullMarked;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

final class ApiKeyFilter extends OncePerRequestFilter {
  private static final String REQUEST_ID_HEADER = "X-Request-Id";
  static final String UNAUTHENTICATED = "UNAUTHENTICATED";
  private final ApiKeyAuthentication keys;
  private final IdentityRequestLimiter requests;

  ApiKeyFilter(ApiKeyAuthentication keys, IdentityRequestLimiter requests) {
    this.keys = keys;
    this.requests = requests;
  }

  @Override
  @NullMarked
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    response.setHeader(REQUEST_ID_HEADER, RequestCorrelation.id());
    response.setHeader("Cache-Control", "no-store");
    try {
      requests.check("merchant-api-ip:" + request.getRemoteAddr(), 600, Duration.ofMinutes(1));
    } catch (IdentityRequestLimiter.RateLimited limited) {
      response.setHeader(
          HttpHeaders.RETRY_AFTER, limited.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
      error(response, 429, "RATE_LIMITED");
      return;
    }
    if (hasScopeOverride(request)) {
      error(response, 400, "API_KEY_SCOPE_IS_FIXED");
      return;
    }
    filterAuthenticatedRequest(request, response, chain);
  }

  private void filterAuthenticatedRequest(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    var execution = authenticate(request, response);
    if (execution == null || !allowRoute(request, response)) return;
    installContextAndFilter(request, response, chain, execution);
  }

  private static boolean hasScopeOverride(HttpServletRequest request) {
    return request.getHeader("X-Organization-Id") != null
        || request.getHeader("X-Environment") != null;
  }

  private com.safostudio.payment.shared.security.ExecutionContext authenticate(
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    var headers = Collections.list(request.getHeaders("Authorization"));
    if (!validAuthorizationHeader(headers)) {
      error(response, 401, UNAUTHENTICATED);
      return null;
    }
    try {
      return keys.authenticate(
          headers.getFirst().substring(7), response.getHeader(REQUEST_ID_HEADER));
    } catch (BadCredentialsException invalid) {
      error(response, 401, UNAUTHENTICATED);
      return null;
    } catch (ApiKeyAuthentication.RateLimited limited) {
      response.setHeader("Retry-After", "60");
      error(response, 429, "RATE_LIMITED");
      return null;
    } catch (DataAccessException
        | org.springframework.transaction.TransactionException unavailable) {
      error(response, 503, "TEMPORARILY_UNAVAILABLE");
      return null;
    }
  }

  private static boolean validAuthorizationHeader(java.util.List<String> headers) {
    return headers.size() == 1
        && headers.getFirst().regionMatches(true, 0, "Bearer ", 0, 7)
        && headers.getFirst().length() <= 100;
  }

  private static boolean allowRoute(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    String path = request.getRequestURI();
    boolean payment = path.matches("/api/v1/payments/[^/]+");
    boolean refunds = path.matches("/api/v1/payments/[^/]+/refunds");
    boolean collection = path.equals("/api/v1/payments");
    boolean cancel = path.matches("/api/v1/payments/[^/]+/refunds/[^/]+/cancel");
    if (!payment && !refunds && !collection && !cancel) {
      error(response, 404, "NOT_FOUND");
      return false;
    }
    boolean allowed =
        "GET".equals(request.getMethod()) && (payment || refunds)
            || "POST".equals(request.getMethod()) && (collection || refunds || cancel);
    if (!allowed) {
      String allowedMethods = allowedMethods(refunds, collection, cancel);
      response.setHeader("Allow", allowedMethods);
      error(response, 405, "METHOD_NOT_ALLOWED");
      return false;
    }
    return true;
  }

  private static String allowedMethods(boolean refunds, boolean collection, boolean cancel) {
    if (collection || cancel) return "POST";
    if (refunds) return "GET, POST";
    return "GET";
  }

  private static void installContextAndFilter(
      HttpServletRequest request,
      HttpServletResponse response,
      FilterChain chain,
      com.safostudio.payment.shared.security.ExecutionContext execution)
      throws ServletException, IOException {
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        UsernamePasswordAuthenticationToken.authenticated(
            execution,
            null,
            execution.permissions().stream().map(SimpleGrantedAuthority::new).toList()));
    SecurityContextHolder.setContext(context);
    try {
      chain.doFilter(request, response);
    } finally {
      SecurityContextHolder.clearContext();
    }
  }

  static void error(HttpServletResponse response, int status, String code) throws IOException {
    if (response.getHeader(REQUEST_ID_HEADER) == null)
      response.setHeader(REQUEST_ID_HEADER, UUID.randomUUID().toString());
    response.setStatus(status);
    response.setContentType("application/json");
    response.setHeader("Cache-Control", "no-store");
    if (status == 401) response.setHeader("WWW-Authenticate", "Bearer");
    response
        .getWriter()
        .write(
            "{\"code\":\""
                + code
                + "\",\"requestId\":\""
                + response.getHeader(REQUEST_ID_HEADER)
                + "\"}");
  }
}
