package com.safostudio.payment.user.auth.api;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Bounded local abuse guard. Distributed enforcement belongs at the deployment edge. */
@Component
public class IdentityRequestLimiter {
  private static final Duration IDENTITY_WINDOW = Duration.ofMinutes(10);
  private static final int MAX_KEYS = 10_000;

  private record Window(Instant expiresAt, int count) {}

  private final Map<String, Window> windows = new HashMap<>();
  private final Clock clock;
  private Instant nextSweep = Instant.MIN;

  public IdentityRequestLimiter() {
    this(Clock.systemUTC());
  }

  IdentityRequestLimiter(Clock clock) {
    this.clock = clock;
  }

  public void check(String key, int limit) {
    check(key, limit, IDENTITY_WINDOW);
  }

  public synchronized void check(String key, int limit, Duration duration) {
    Instant now = clock.instant();
    var window = windows.get(key);
    if (window != null && !window.expiresAt().isAfter(now)) {
      windows.remove(key);
      window = null;
    }
    if (window != null && window.count() >= limit) {
      var remaining = Duration.between(now, window.expiresAt());
      throw new RateLimited(remaining.toSeconds() + (remaining.getNano() == 0 ? 0 : 1));
    }
    if (window == null && windows.size() >= MAX_KEYS) {
      if (!now.isBefore(nextSweep)) {
        windows.entrySet().removeIf(e -> !e.getValue().expiresAt().isAfter(now));
        nextSweep = now.plusSeconds(1);
      }
      if (windows.size() >= MAX_KEYS) throw new RateLimited(duration.toSeconds());
    }
    windows.put(
        key,
        new Window(
            window == null ? now.plus(duration) : window.expiresAt(),
            window == null ? 1 : window.count() + 1));
  }

  public static final class RateLimited extends ResponseStatusException {
    private final HttpHeaders headers = new HttpHeaders();

    RateLimited(long retryAfter) {
      super(HttpStatus.TOO_MANY_REQUESTS, "Too many requests; try later");
      headers.set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter));
    }

    @Override
    public HttpHeaders getHeaders() {
      return headers;
    }
  }
}
