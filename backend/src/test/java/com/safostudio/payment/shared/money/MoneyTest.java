package com.safostudio.payment.shared.money;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.safostudio.payment.shared.exception.BusinessException;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class MoneyTest {
  @Test
  void currencyMinorUnitsAreExactAndNeverSilentlyRounded() {
    assertEquals("10.00", Money.parse("10.0000", "USD").decimal());
    assertEquals("10", Money.parse("10", "JPY").decimal());
    assertEquals("1.001", Money.parse("1.001", "KWD").decimal());
    assertThrows(BusinessException.class, () -> Money.parse("1.001", "USD"));
    assertThrows(BusinessException.class, () -> Money.parse("1.1", "JPY"));
    assertThrows(BusinessException.class, () -> Money.parse("1.0001", "KWD"));
  }

  @Test
  void maximumPrecisionIsPreservedAndOverflowIsRejected() {
    var maximum = Money.parse("999999999999999.99", "USD");
    assertEquals("999999999999999.99", maximum.decimal());
    assertThrows(BusinessException.class, () -> maximum.add(Money.parse("0.01", "USD")));
    assertThrows(BusinessException.class, () -> Money.parse("1000000000000000", "USD"));
  }

  @Test
  void zeroFeeIsValidButCommandsMustBePositive() {
    var zero = Money.parse("0", "EUR");
    assertEquals("0.00", zero.decimal());
    assertThrows(BusinessException.class, zero::positive);
    assertThrows(BusinessException.class, () -> new Money(new BigDecimal("-1"), "EUR"));
  }

  @Test
  void arithmeticRejectsOtherCurrenciesAndInsufficientAmounts() {
    var usd = Money.parse("1", "USD");
    assertThrows(BusinessException.class, () -> usd.add(Money.parse("1", "EUR")));
    assertThrows(BusinessException.class, () -> usd.subtract(Money.parse("1.01", "USD")));
  }

  @Test
  void externalDecimalsRejectExponentSignsWhitespaceAndExcessPrecision() {
    for (var value : new String[] {"", " 1", "+1", "-1", "1e2", "NaN", "1.12345"})
      assertThrows(BusinessException.class, () -> Money.parse(value, "USD"));
    for (var currency : new String[] {null, "usd", "ZZZ", "XXX", "US"})
      assertThrows(BusinessException.class, () -> Money.parse("1", currency));
  }
}
