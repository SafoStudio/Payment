package com.safostudio.payment.user.auth.api;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Bounded local abuse guard. Distributed enforcement belongs at the deployment edge. */
@Component
public class IdentityRequestLimiter {
  private record Window(Instant expiresAt, int count) {}

  private final Map<String, Window> windows = new HashMap<>();

  public synchronized void check(String key, int limit) {
    Instant now = Instant.now();
    windows.entrySet().removeIf(e -> !e.getValue().expiresAt().isAfter(now));
    var window = windows.get(key);
    if ((window != null && window.count() >= limit) || (window == null && windows.size() >= 10000))
      throw new ResponseStatusException(
          HttpStatus.TOO_MANY_REQUESTS, "Too many requests; try later");
    windows.put(
        key,
        new Window(
            window == null ? now.plusSeconds(600) : window.expiresAt(),
            window == null ? 1 : window.count() + 1));
  }
}
