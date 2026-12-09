package com.safostudio.payment.fee.domain;

import com.safostudio.payment.shared.money.Money;
import java.math.BigDecimal;

/** First refund policy: retain the original platform fee; charge no additional platform fee. */
public final class RefundFeePolicy {
  private RefundFeePolicy() {}

  public static final String ORIGINAL = "RETAIN_ORIGINAL";
  public static final String ADDITIONAL = "NO_ADDITIONAL_FEE";

  public static Money additionalFee(Money refund) {
    refund.positive();
    return new Money(BigDecimal.ZERO, refund.currency());
  }

  public static Money returnedOriginal(Money originalFee) {
    return new Money(BigDecimal.ZERO, originalFee.currency());
  }
}
