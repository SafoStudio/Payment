package com.safostudio.payment.provider.domain;

import java.math.BigDecimal;

public record ProviderCapability(
    String method,
    String currency,
    boolean salesEnabled,
    boolean refundsEnabled,
    boolean statusEnabled,
    BigDecimal minAmount,
    BigDecimal maxAmount) {
  public ProviderCapability {
    if (method == null
        || !method.matches("[A-Z_]{1,40}")
        || currency == null
        || !currency.matches("[A-Z]{3}"))
      throw new IllegalArgumentException("Invalid method or currency");
    if (minAmount == null
        || maxAmount == null
        || minAmount.signum() <= 0
        || maxAmount.compareTo(minAmount) < 0
        || minAmount.scale() > 4
        || maxAmount.scale() > 4
        || maxAmount.compareTo(new BigDecimal("999999999999999.9999")) > 0)
      throw new IllegalArgumentException("Invalid capability limits");
  }
}
