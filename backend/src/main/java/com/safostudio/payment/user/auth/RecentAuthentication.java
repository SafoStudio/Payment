package com.safostudio.payment.user.auth;

import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.time.Instant;
import org.springframework.http.HttpStatus;

public final class RecentAuthentication {
  private static final Duration WINDOW = Duration.ofMinutes(10);
  public static final String REQUIRED_HEADER = "X-Reauthentication-Required";

  private RecentAuthentication() {}

  public static boolean isRecent(Instant signedInAt, Instant now) {
    return signedInAt != null
        && !signedInAt.isAfter(now)
        && now.isBefore(signedInAt.plus(WINDOW));
  }

  static void reject(HttpServletResponse response) {
    response.setHeader(REQUIRED_HEADER, "1");
    response.setHeader("Cache-Control", "no-store");
    response.setStatus(HttpStatus.FORBIDDEN.value());
  }
}
