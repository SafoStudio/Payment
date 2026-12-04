package com.safostudio.payment.ledger.idempotency.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PaymentRequestFingerprintTest {
  private static final UUID ORG = UUID.fromString("20000000-0000-0000-0000-000000000001");
  private static final UUID BINDING = UUID.fromString("20000000-0000-0000-0000-000000000002");

  @Test
  void decimalSpellingsHaveTheSameFingerprintWithoutLosingLargeAmountPrecision() {
    var expected = fingerprint("999999999999999.99", "USD", "invoice-1");
    assertTrue(expected.matches("[0-9a-f]{64}"));
    assertEquals(expected, fingerprint("999999999999999.9900", "USD", "invoice-1"));
    assertNotEquals(expected, fingerprint("999999999999999.98", "USD", "invoice-1"));
    assertEquals(fingerprint("10", "USD", null), fingerprint("10.00", "USD", null));
  }

  @Test
  void scopeBindingCurrencyMethodAndMerchantReferenceArePartOfTheRequest() {
    var base = fingerprint("10", "USD", "invoice-1");
    assertNotEquals(
        base,
        PaymentRequestFingerprint.compute(
            UUID.randomUUID(),
            Environment.SANDBOX,
            BINDING,
            Money.parse("10", "USD"),
            "CARD",
            "invoice-1"));
    assertNotEquals(
        base,
        PaymentRequestFingerprint.compute(
            ORG, Environment.LIVE, BINDING, Money.parse("10", "USD"), "CARD", "invoice-1"));
    assertNotEquals(
        base,
        PaymentRequestFingerprint.compute(
            ORG,
            Environment.SANDBOX,
            UUID.randomUUID(),
            Money.parse("10", "USD"),
            "CARD",
            "invoice-1"));
    assertNotEquals(
        base,
        PaymentRequestFingerprint.compute(
            ORG, Environment.SANDBOX, BINDING, Money.parse("10", "USD"), "WALLET", "invoice-1"));
    assertNotEquals(base, fingerprint("10", "EUR", "invoice-1"));
    assertNotEquals(base, fingerprint("10", "USD", "invoice-2"));
    assertNotEquals(base, fingerprint("10", "USD", null));
    assertNotEquals(fingerprint("10", "USD", "a|b"), fingerprint("10", "USD", "a\nb"));
  }

  @Test
  void invalidMoneyAndNoncanonicalMethodCannotReceiveAValidFingerprint() {
    assertThrows(BusinessException.class, () -> fingerprint("0", "USD", null));
    assertThrows(BusinessException.class, () -> fingerprint("1.001", "USD", null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            PaymentRequestFingerprint.compute(
                ORG, Environment.SANDBOX, BINDING, Money.parse("10", "USD"), "card", null));
    assertThrows(IllegalArgumentException.class, () -> fingerprint("10", "USD", " "));
  }

  private String fingerprint(String amount, String currency, String merchantReference) {
    return PaymentRequestFingerprint.compute(
        ORG,
        Environment.SANDBOX,
        BINDING,
        Money.parse(amount, currency),
        "CARD",
        merchantReference);
  }
}
