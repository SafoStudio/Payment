package com.safostudio.payment.provider.domain;

import com.safostudio.payment.provider.adapter.ProviderRequest.Operation;
import com.safostudio.payment.provider.adapter.ProviderResult;
import java.util.UUID;

/** Normalized authenticated facts only; never store arbitrary webhook JSON or organization IDs. */
public record ProviderEvent(
    String eventId,
    String eventType,
    String objectReference,
    UUID providerOperationId,
    Operation operation,
    ProviderResult result) {
  public ProviderEvent {
    required(eventId);
    required(eventType);
    if (objectReference != null) required(objectReference);
    if ((operation == null) != (result == null))
      throw new IllegalArgumentException("Operation and result must both be present or absent");
    if (result != null) {
      switch (result.outcome()) {
        case CONFIRMED_SUCCESS, FINAL_DECLINE, PENDING, CUSTOMER_ACTION -> {}
        default ->
            throw new IllegalArgumentException("Webhook cannot prove local submission errors");
      }
    }
  }

  private static void required(String value) {
    if (value == null || value.isBlank() || value.length() > 255)
      throw new IllegalArgumentException("Invalid provider event identifier");
  }

  @Override
  public String toString() {
    return "ProviderEvent[REDACTED]";
  }
}
