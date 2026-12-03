package com.safostudio.payment.provider.adapter;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

public record ProviderRequest(
    com.safostudio.payment.shared.security.ExecutionContext.Environment environment,
    UUID paymentId,
    UUID operationId,
    String paymentReference,
    BigDecimal amount,
    String currency,
    String method,
    String config,
    Map<String, String> metadata,
    Map<String, String> credentials) {
  public ProviderRequest {
    if (environment == null) throw new IllegalArgumentException("Environment required");
    if (paymentId == null) {
      throw new IllegalArgumentException("paymentId is required");
    }
    if (operationId == null) {
      throw new IllegalArgumentException("operationId is required");
    }
    if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
      throw new IllegalArgumentException("amount must be positive");
    }
    if (currency == null || !currency.matches("^[A-Z]{3}$")) {
      throw new IllegalArgumentException("currency must be ISO-4217");
    }
    if (method == null || method.isBlank()) {
      throw new IllegalArgumentException("method is required");
    }
    metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    credentials = credentials == null ? Map.of() : Map.copyOf(credentials);
  }

  @Override
  public String toString() {
    return "ProviderRequest[operationId="
        + operationId
        + ", credentials=REDACTED, config=REDACTED, metadata=REDACTED]";
  }
}
