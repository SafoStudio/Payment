package com.safostudio.payment.payment.domain;

import com.safostudio.payment.shared.money.Money;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.NonNull;

/** Internal accepted-intent command. The business deadline is independent of client wait time. */
public record PaymentCommand(
    UUID bindingId,
    Money amount,
    String method,
    String merchantReference,
    String idempotencyKey,
    Instant businessDeadline,
    int httpTimeoutMs) {
  public PaymentCommand {
    Objects.requireNonNull(bindingId);
    Objects.requireNonNull(amount).positive();
    Objects.requireNonNull(businessDeadline);
    if (method == null || !method.matches("[A-Z][A-Z0-9_]{0,39}"))
      throw new IllegalArgumentException("Canonical method required");
    if (merchantReference != null
        && (merchantReference.isBlank() || merchantReference.length() > 200))
      throw new IllegalArgumentException("Invalid merchant reference");
    if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 200)
      throw new IllegalArgumentException("Idempotency key required");
    if (httpTimeoutMs < 100 || httpTimeoutMs > 120000)
      throw new IllegalArgumentException("Provider timeout must be 100..120000ms");
  }

  @Override
  public @NonNull String toString() {
    return "PaymentCommand[bindingId=" + bindingId + ", request=REDACTED]";
  }
}
