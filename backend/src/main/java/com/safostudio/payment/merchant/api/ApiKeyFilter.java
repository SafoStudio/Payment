package com.safostudio.payment.merchant.api;

import com.safostudio.payment.merchant.service.ApiKeyAuthentication;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

final class ApiKeyFilter extends OncePerRequestFilter {
  private final ApiKeyAuthentication keys;

  ApiKeyFilter(ApiKeyAuthentication keys) {
    this.keys = keys;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    response.setHeader("X-Request-Id", UUID.randomUUID().toString());
    response.setHeader("Cache-Control", "no-store");
    if (request.getHeader("X-Organization-Id") != null
        || request.getHeader("X-Environment") != null) {
      error(response, 400, "API_KEY_SCOPE_IS_FIXED");
      return;
    }
    var headers = Collections.list(request.getHeaders("Authorization"));
    if (headers.size() != 1
        || !headers.getFirst().regionMatches(true, 0, "Bearer ", 0, 7)
        || headers.getFirst().length() > 100) {
      error(response, 401, "UNAUTHENTICATED");
      return;
    }
    com.safostudio.payment.shared.security.ExecutionContext execution;
    try {
      execution =
          keys.authenticate(headers.getFirst().substring(7), response.getHeader("X-Request-Id"));
    } catch (BadCredentialsException invalid) {
      error(response, 401, "UNAUTHENTICATED");
      return;
    } catch (ApiKeyAuthentication.RateLimited limited) {
      response.setHeader("Retry-After", "60");
      error(response, 429, "RATE_LIMITED");
      return;
    } catch (DataAccessException
        | org.springframework.transaction.TransactionException unavailable) {
      error(response, 503, "TEMPORARILY_UNAVAILABLE");
      return;
    }
    String path = request.getRequestURI();
    boolean payment = path.matches("/api/v1/payments/[^/]+");
    boolean refunds = path.matches("/api/v1/payments/[^/]+/refunds");
    boolean collection = path.equals("/api/v1/payments");
    boolean cancel = path.matches("/api/v1/payments/[^/]+/refunds/[^/]+/cancel");
    if (!payment && !refunds && !collection && !cancel) {
      error(response, 404, "NOT_FOUND");
      return;
    }
    boolean allowed =
        "GET".equals(request.getMethod()) && (payment || refunds)
            || "POST".equals(request.getMethod()) && (collection || refunds || cancel);
    if (!allowed) {
      response.setHeader("Allow", collection || cancel ? "POST" : refunds ? "GET, POST" : "GET");
      error(response, 405, "METHOD_NOT_ALLOWED");
      return;
    }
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
    if (response.getHeader("X-Request-Id") == null)
      response.setHeader("X-Request-Id", UUID.randomUUID().toString());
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
                + response.getHeader("X-Request-Id")
                + "\"}");
  }
}
