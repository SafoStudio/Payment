package com.safostudio.payment.provider.adapter;

import com.safostudio.payment.shared.money.Money;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.NonNull;

/**
 * paymentReference identifies the original charge; operationReference identifies this SALE/REFUND.
 */
public record ProviderRequest(
    com.safostudio.payment.shared.security.ExecutionContext.Environment environment,
    UUID paymentId,
    UUID operationId,
    Operation operation,
    String paymentReference,
    String operationReference,
    BigDecimal amount,
    String currency,
    String method,
    String config,
    Map<String, String> metadata,
    Map<String, String> credentials) {
  public enum Operation {
    SALE,
    REFUND
  }

  public ProviderRequest {
    if (environment == null) throw new IllegalArgumentException("Environment required");
    if (operation == null) throw new IllegalArgumentException("Operation required");
    if (paymentId == null) {
      throw new IllegalArgumentException("paymentId is required");
    }
    if (operationId == null) {
      throw new IllegalArgumentException("operationId is required");
    }
    amount = new Money(amount, currency).positive().amount();
    if (method == null || method.isBlank()) {
      throw new IllegalArgumentException("method is required");
    }
    metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    credentials = credentials == null ? Map.of() : Map.copyOf(credentials);
  }

  @Override
  public @NonNull String toString() {
    return "ProviderRequest[operationId="
        + operationId
        + ", credentials=REDACTED, config=REDACTED, metadata=REDACTED]";
  }
}
