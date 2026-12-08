package com.safostudio.payment.provider.adapter;

import org.jspecify.annotations.NonNull;

/** Normalized evidence only. Raw PSP payloads, credentials and customer data do not belong here. */
public record ProviderResult(
    Outcome outcome, String providerReference, String code, String customerActionUrl) {
  public ProviderResult(Outcome outcome, String providerReference, String code) {
    this(outcome, providerReference, code, null);
  }

  public enum Outcome {
    CONFIRMED_SUCCESS,
    FINAL_DECLINE,
    PENDING,
    CUSTOMER_ACTION,
    TRANSIENT_FAILURE,
    NOT_EXECUTED,
    UNKNOWN,
    CONFIGURATION_ERROR,
    VALIDATION_REJECTED
  }

  public ProviderResult {
    if (outcome == null) throw new IllegalArgumentException("Outcome required");
    validateCustomerAction(outcome, customerActionUrl);
    if (providerReference != null
        && (providerReference.isBlank() || providerReference.length() > 255))
      throw new IllegalArgumentException("Invalid provider reference");
    if (outcome == Outcome.CONFIRMED_SUCCESS && providerReference == null)
      throw new IllegalArgumentException("Confirmed success requires a provider reference");
    if ((outcome == Outcome.TRANSIENT_FAILURE || outcome == Outcome.NOT_EXECUTED)
        && providerReference != null)
      throw new IllegalArgumentException(
          "Non-submission cannot carry a remote operation reference");
    if (code != null && !code.matches("[A-Z0-9_]{1,80}"))
      throw new IllegalArgumentException("Diagnostic code must be normalized");
    if (switch (outcome) {
      case FINAL_DECLINE,
          TRANSIENT_FAILURE,
          NOT_EXECUTED,
          UNKNOWN,
          CONFIGURATION_ERROR,
          VALIDATION_REJECTED ->
          code == null;
      default -> false;
    }) throw new IllegalArgumentException("Failure or uncertainty requires a diagnostic code");
  }

  private static void validateCustomerAction(Outcome outcome, String customerActionUrl) {
    if (customerActionUrl == null) return;
    try {
      var uri = java.net.URI.create(customerActionUrl);
      if (outcome != Outcome.CUSTOMER_ACTION
          || customerActionUrl.length() > 2048
          || uri.getHost() == null
          || !(uri.getScheme().equals("https") || uri.getScheme().equals("http"))
          || uri.getRawUserInfo() != null) throw new IllegalArgumentException();
    } catch (RuntimeException invalid) {
      throw new IllegalArgumentException("Invalid hosted customer action");
    }
  }

  /** Only for a failure known to have occurred before the PSP accepted the operation. */
  public static ProviderResult notSubmitted(String code) {
    return new ProviderResult(Outcome.TRANSIENT_FAILURE, null, code);
  }

  /** A timeout, lost response or undecodable response never proves non-execution. */
  public static ProviderResult unknown(String code) {
    return new ProviderResult(Outcome.UNKNOWN, null, code);
  }

  /** Authoritative status proof: neither accepted nor capable of executing later under this key. */
  public static ProviderResult notExecuted(String code) {
    return new ProviderResult(Outcome.NOT_EXECUTED, null, code);
  }

  public static ProviderResult succeeded(String reference) {
    return new ProviderResult(Outcome.CONFIRMED_SUCCESS, reference, null);
  }

  @Override
  public @NonNull String toString() {
    return "ProviderResult[outcome=" + outcome + ", details=REDACTED]";
  }
}
