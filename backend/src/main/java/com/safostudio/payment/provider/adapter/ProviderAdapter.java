package com.safostudio.payment.provider.adapter;

/**
 * Implementations must use the operation ID as the provider idempotency key. A worker may repeat
 * the call if it stops before persisting the provider result.
 */
public interface ProviderAdapter {

  String adapterKey();

  boolean supports(
      com.safostudio.payment.shared.security.ExecutionContext.Environment environment,
      String operation,
      String method,
      String currency);

  ProviderResult authorize(ProviderRequest request);

  /** The request includes the reference returned when the original payment was approved. */
  ProviderResult refund(ProviderRequest request);

  ProviderResult status(ProviderRequest request);
}
