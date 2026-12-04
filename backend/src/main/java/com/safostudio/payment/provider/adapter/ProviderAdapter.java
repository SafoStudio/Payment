package com.safostudio.payment.provider.adapter;

/**
 * Implementations must use the operation ID as the stable provider idempotency key. After losing a
 * response, query the same operation before considering another submission. TRANSIENT_FAILURE
 * proves non-submission; ambiguous transport/decoding errors must return UNKNOWN. Capabilities
 * advertise only operations actually supported by the adapter.
 */
public interface ProviderAdapter {

  String adapterKey();

  boolean supports(
      com.safostudio.payment.shared.security.ExecutionContext.Environment environment,
      String operation,
      String method,
      String currency);

  ProviderResult initiate(ProviderRequest request);

  /** The request includes the reference returned when the original payment was approved. */
  ProviderResult refund(ProviderRequest request);

  /**
   * Query by original operation ID and, when available, remote reference; never create a charge.
   */
  ProviderResult status(ProviderRequest request);
}
