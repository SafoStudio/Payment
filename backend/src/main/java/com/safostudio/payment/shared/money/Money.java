package com.safostudio.payment.shared.money;

import com.safostudio.payment.shared.exception.BusinessException;
import java.math.BigDecimal;

/** Exact nonnegative value. Zero is useful for fees/balances, not operation commands. */
public record Money(BigDecimal amount, String currency) {
  public Money {
    amount = CurrencyPolicy.exact(amount, currency);
  }

  public static Money parse(String amount, String currency) {
    return new Money(CurrencyPolicy.parse(amount), currency);
  }

  public Money positive() {
    if (amount.signum() == 0) throw BusinessException.invalidAmount();
    return this;
  }

  public Money add(Money other) {
    sameCurrency(other);
    return new Money(amount.add(other.amount), currency);
  }

  public Money subtract(Money other) {
    sameCurrency(other);
    return new Money(amount.subtract(other.amount), currency);
  }

  private void sameCurrency(Money other) {
    if (other == null || !currency.equals(other.currency))
      throw BusinessException.validationError("Currency mismatch");
  }

  public String decimal() {
    return amount.toPlainString();
  }
}
