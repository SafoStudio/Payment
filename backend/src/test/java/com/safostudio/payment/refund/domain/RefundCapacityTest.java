package com.safostudio.payment.refund.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RefundCapacityTest {
  @Test
  void requestsHoldQuotaWithoutPretendingToBeConfirmedRefunds() {
    var capacity = new RefundCapacity(usd("100"), usd("0"), usd("100"));
    assertEquals("0.00", capacity.refundable().decimal());
    assertEquals(RefundCapacity.Summary.NOT_REFUNDED, capacity.summary());
    assertThrows(BusinessException.class, () -> capacity.require(usd("0.01")));
  }

  @Test
  void partialAndFullAreDerivedFromAmountsWithoutRoundingOrFloat() {
    var partial = new RefundCapacity(usd("100"), usd("30"), usd("70"));
    assertEquals(RefundCapacity.Summary.PARTIALLY_REFUNDED, partial.summary());
    var complete = new RefundCapacity(usd("100"), usd("100"), usd("0"));
    assertEquals(RefundCapacity.Summary.FULLY_REFUNDED, complete.summary());
    new RefundCapacity(usd("999999999999999.99"), usd("999999999999999.98"), usd("0"))
        .require(usd("0.01"));
    assertThrows(
        BusinessException.class, () -> new RefundCapacity(usd("100"), usd("60"), usd("60")));
    assertThrows(BusinessException.class, () -> partial.require(Money.parse("1", "EUR")));
    assertThrows(BusinessException.class, () -> partial.require(usd("0")));
  }

  @Test
  void refundFingerprintIsCanonicalAndIndependentFromTheCommandKey() {
    var org = UUID.randomUUID();
    var payment = UUID.randomUUID();
    var original = new RefundRequestCommand(payment, usd("10"), "first", "Возврат ∣ 雪");
    var hash = RefundRequestFingerprint.compute(org, Environment.SANDBOX, original);
    assertEquals(
        hash,
        RefundRequestFingerprint.compute(
            org,
            Environment.SANDBOX,
            new RefundRequestCommand(payment, usd("10.00"), "another", "Возврат ∣ 雪")));
    assertNotEquals(hash, RefundRequestFingerprint.compute(org, Environment.LIVE, original));
    assertNotEquals(
        hash, RefundRequestFingerprint.compute(UUID.randomUUID(), Environment.SANDBOX, original));
    assertNotEquals(
        hash,
        RefundRequestFingerprint.compute(
            org,
            Environment.SANDBOX,
            new RefundRequestCommand(payment, usd("10"), "first", "Changed reason")));
    assertFalse(original.toString().contains(original.reason()));
  }

  private Money usd(String amount) {
    return Money.parse(amount, "USD");
  }
}
