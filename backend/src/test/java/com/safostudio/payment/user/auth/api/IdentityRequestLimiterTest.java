package com.safostudio.payment.user.auth.api;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

class IdentityRequestLimiterTest {
  @Test
  void requestBudgetsHaveIndependentKeysAndReopenAtTheWindowBoundary() {
    var clock = new AdjustableClock();
    var limits = new IdentityRequestLimiter(clock);
    var minute = Duration.ofMinutes(1);
    limits.check("graphql-user:one", 2, minute);
    limits.check("graphql-user:one", 2, minute);

    var exhausted =
        assertThrows(
            IdentityRequestLimiter.RateLimited.class,
            () -> limits.check("graphql-user:one", 2, minute));
    assertEquals("60", exhausted.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
    assertDoesNotThrow(() -> limits.check("graphql-user:two", 2, minute));
    clock.now = clock.now.plusSeconds(60);
    assertDoesNotThrow(() -> limits.check("graphql-user:one", 2, minute));
  }

  private static final class AdjustableClock extends Clock {
    private Instant now = Instant.parse("2026-12-10T12:00:00Z");

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(now, zone);
    }

    @Override
    public Instant instant() {
      return now;
    }
  }
}
