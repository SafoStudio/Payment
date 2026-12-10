package com.safostudio.payment.shared.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class RequestCorrelation extends OncePerRequestFilter {
  private static final String KEY = "requestId";
  private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(RequestCorrelation.class);

  public static String id() {
    var existing = MDC.get(KEY);
    return existing == null ? UUID.randomUUID().toString() : existing;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    var previous = MDC.get(KEY);
    var id = UUID.randomUUID().toString();
    MDC.put(KEY, id);
    response.setHeader("X-Request-Id", id);
    var start = System.nanoTime();
    try {
      chain.doFilter(request, response);
    } finally {
      if (response.getStatus() >= 500)
        LOG.warn(
            "HTTP operation failed status={} durationMs={}",
            response.getStatus(),
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
      if (previous == null) MDC.remove(KEY);
      else MDC.put(KEY, previous);
    }
  }
}
