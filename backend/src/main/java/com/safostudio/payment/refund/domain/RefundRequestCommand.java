package com.safostudio.payment.refund.domain;

import com.safostudio.payment.shared.money.Money;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.NonNull;

/** A quota request; approval and merchant/PSP money reservation are separate steps. */
public record RefundRequestCommand(UUID paymentId, Money amount, String key, String reason) {
  public RefundRequestCommand {
    Objects.requireNonNull(paymentId);
    Objects.requireNonNull(amount).positive();
    if (key == null || key.isBlank() || key.length() > 200)
      throw new IllegalArgumentException("Refund key required");
    if (reason == null || reason.isBlank() || reason.length() > 500)
      throw new IllegalArgumentException("Refund reason required");
  }

  @Override
  public @NonNull String toString() {
    return "RefundRequestCommand[paymentId=" + paymentId + ", request=REDACTED]";
  }
}
