package com.safostudio.payment.fee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.safostudio.payment.fee.domain.FeeCalculator;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.money.Money;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class FeeCalculatorTest {
  private static FeeCalculator.Terms terms(String currency, String fixed, String percentage) {
    return new FeeCalculator.Terms(
        UUID.randomUUID(), 7, currency, new BigDecimal(fixed), new BigDecimal(percentage));
  }

  @Test
  void calculationRoundsOnlyOnceAndRetainsImmutableTerms() {
    var terms = terms("USD", "0.0050", "0.005000");
    var quote = FeeCalculator.quote(Money.parse("100", "USD"), terms);
    assertEquals("0.01", quote.fee().decimal());
    assertEquals("99.99", quote.net().decimal());
    assertEquals(terms.agreementId(), quote.snapshot().agreementId());
    assertEquals(7, quote.snapshot().version());
    assertEquals("0.0050", quote.snapshot().fixed());
    assertEquals("0.005000", quote.snapshot().percentage());
    assertEquals("HALF_UP", quote.snapshot().rounding());
    assertEquals("100.00", quote.snapshot().gross());
  }

  @Test
  void halfMinorUnitUsesExplicitCurrencyRounding() {
    assertEquals(
        "0.01",
        FeeCalculator.quote(Money.parse("1", "USD"), terms("USD", "0.005", "0")).fee().decimal());
    assertEquals(
        "2",
        FeeCalculator.quote(Money.parse("100", "JPY"), terms("JPY", "1.5", "0")).fee().decimal());
    assertEquals(
        "0.001",
        FeeCalculator.quote(Money.parse("1", "KWD"), terms("KWD", "0.0005", "0")).fee().decimal());
  }

  @Test
  void zeroFeeAndFullFeeAreExplicitRatherThanMissingAgreementFallbacks() {
    assertEquals(
        "0.00",
        FeeCalculator.quote(Money.parse("10", "USD"), terms("USD", "0", "0")).fee().decimal());
    assertEquals(
        "0.00",
        FeeCalculator.quote(Money.parse("10", "USD"), terms("USD", "0", "100")).net().decimal());
    assertThrows(
        BusinessException.class, () -> FeeCalculator.quote(Money.parse("10", "USD"), null));
  }

  @Test
  void rejectsMismatchedTermsInvalidPercentageAndFeesExceedingGross() {
    assertThrows(
        BusinessException.class,
        () -> FeeCalculator.quote(Money.parse("10", "USD"), terms("EUR", "0", "1")));
    assertThrows(BusinessException.class, () -> terms("USD", "0", "100.000001"));
    assertThrows(BusinessException.class, () -> terms("USD", "-1", "1"));
    assertThrows(
        BusinessException.class,
        () -> FeeCalculator.quote(Money.parse("10", "USD"), terms("USD", "0.01", "100")));
  }
}
