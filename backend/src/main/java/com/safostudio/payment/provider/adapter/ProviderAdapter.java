package com.safostudio.payment.provider.adapter;

import java.util.Set;

/**
 * Implementations must use the operation ID as the provider idempotency key.
 * A worker may repeat the call if it stops before persisting the provider result.
 */
public interface ProviderAdapter {

  String adapterKey();

  default Set<String> legacyKeys() {
    return Set.of();
  }

  ProviderResult authorize(ProviderRequest request);

  /** The request includes the reference returned when the original payment was approved. */
  ProviderResult refund(ProviderRequest request);
}
