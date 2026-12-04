package com.safostudio.payment.provider.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.safostudio.payment.provider.adapter.ProviderRequest.Operation;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.adapter.ProviderResult.Outcome;
import org.junit.jupiter.api.Test;

class ProviderEventTest {
  @Test
  void onlyRemoteBusinessFactsCanBeNormalizedAsWebhookEvidence() {
    for (var outcome : Outcome.values()) {
      var result =
          switch (outcome) {
            case CONFIRMED_SUCCESS -> ProviderResult.succeeded("remote");
            case PENDING, CUSTOMER_ACTION -> new ProviderResult(outcome, "remote", null);
            default -> new ProviderResult(outcome, null, "NORMALIZED_CODE");
          };
      switch (outcome) {
        case CONFIRMED_SUCCESS, FINAL_DECLINE, PENDING, CUSTOMER_ACTION ->
            assertEquals(
                result,
                new ProviderEvent("event", "type", "object", null, Operation.REFUND, result)
                    .result());
        default ->
            assertThrows(
                IllegalArgumentException.class,
                () -> new ProviderEvent("event", "type", "object", null, Operation.REFUND, result));
      }
    }
  }

  @Test
  void identifiersAreBoundedAndUnsupportedEventsCannotCarryPartialEvidence() {
    for (String invalid : new String[] {null, "", " ", "x".repeat(256)}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new ProviderEvent(invalid, "type", null, null, null, null));
      assertThrows(
          IllegalArgumentException.class,
          () -> new ProviderEvent("id", invalid, null, null, null, null));
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> new ProviderEvent("id", "type", "", null, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ProviderEvent("id", "type", null, null, Operation.SALE, null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ProviderEvent("id", "type", null, null, null, ProviderResult.succeeded("remote")));
    assertEquals(
        "ProviderEvent[REDACTED]",
        new ProviderEvent("secret-id", "private-type", "private-object", null, null, null)
            .toString());
  }
}
