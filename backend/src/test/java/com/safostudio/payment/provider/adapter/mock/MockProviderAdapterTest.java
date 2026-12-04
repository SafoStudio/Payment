package com.safostudio.payment.provider.adapter.mock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.provider.adapter.ProviderRequest;
import com.safostudio.payment.provider.adapter.ProviderRequest.Operation;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.adapter.ProviderResult.Outcome;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

class MockProviderAdapterTest {
  private final MockProviderAdapter mock = new MockProviderAdapter();

  @Test
  void mockRejectsLiveCallsAndUnsupportedCapabilities() {
    assertFalse(mock.supports(Environment.LIVE, "SALE", "CARD", "USD"));
    assertFalse(mock.supports(Environment.SANDBOX, "SALE", "CARD", "XYZ"));
    assertFalse(mock.supports(Environment.SANDBOX, "PAYOUT", "CARD", "USD"));
    assertFalse(mock.supports(Environment.SANDBOX, "PROVIDER_INITIATED_REFUND", "CARD", "USD"));
    assertThrows(AccessDeniedException.class, () -> mock.initiate(request(Environment.LIVE)));
    assertThrows(AccessDeniedException.class, () -> mock.refund(request(Environment.LIVE)));
    assertThrows(AccessDeniedException.class, () -> mock.status(request(Environment.LIVE)));
  }

  @Test
  void repeatsOperationReferenceAndRedactsRequestsAndResults() {
    var request = request(Environment.SANDBOX);
    var first = mock.initiate(request);
    assertEquals(Outcome.CONFIRMED_SUCCESS, first.outcome());
    assertEquals(first.providerReference(), mock.initiate(request).providerReference());
    assertEquals(first.providerReference(), mock.status(request).providerReference());
    assertFalse(request.toString().contains("test-secret-value"));
    assertFalse(first.toString().contains(first.providerReference()));
  }

  @Test
  void lostResponseIsUnknownAndStatusRecoversTheSameSaleOrRefundOperation() {
    for (Operation operation : Operation.values()) {
      var request = scenario(operation, "TIMEOUT");
      var result = operation == Operation.SALE ? mock.initiate(request) : mock.refund(request);
      assertEquals(Outcome.UNKNOWN, result.outcome());
      var recovered = mock.status(request);
      assertEquals(Outcome.CONFIRMED_SUCCESS, recovered.outcome());
      assertTrue(recovered.providerReference().endsWith(request.operationId().toString()));
      assertEquals(recovered, mock.status(request));
      assertEquals(
          result, operation == Operation.SALE ? mock.initiate(request) : mock.refund(request));
    }
  }

  @Test
  void scenarioOutcomesDistinguishWaitingDeclineAndPreSubmissionErrors() {
    var expected =
        Map.of(
            "PENDING", Outcome.PENDING,
            "CUSTOMER_ACTION", Outcome.CUSTOMER_ACTION,
            "DECLINE", Outcome.FINAL_DECLINE,
            "MALFORMED", Outcome.CONFIGURATION_ERROR,
            "TRANSIENT", Outcome.TRANSIENT_FAILURE);
    expected.forEach(
        (behavior, outcome) ->
            assertEquals(outcome, mock.initiate(scenario(Operation.SALE, behavior)).outcome()));
    assertEquals(Outcome.UNKNOWN, mock.status(scenario(Operation.SALE, "TRANSIENT")).outcome());
    assertThrows(
        IllegalArgumentException.class, () -> mock.initiate(scenario(Operation.REFUND, "SUCCESS")));
    assertThrows(
        IllegalArgumentException.class, () -> mock.refund(scenario(Operation.SALE, "SUCCESS")));
  }

  @Test
  void resultsRejectUnnormalizedOrIncompleteEvidence() {
    assertThrows(IllegalArgumentException.class, () -> ProviderResult.succeeded(null));
    assertThrows(IllegalArgumentException.class, () -> ProviderResult.succeeded(" "));
    assertThrows(
        IllegalArgumentException.class, () -> ProviderResult.unknown("raw secret payload"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ProviderResult(Outcome.FINAL_DECLINE, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ProviderResult(Outcome.TRANSIENT_FAILURE, "remote", "NOT_SUBMITTED"));
  }

  private static ProviderRequest scenario(Operation operation, String behavior) {
    return new ProviderRequest(
        Environment.SANDBOX,
        UUID.randomUUID(),
        UUID.randomUUID(),
        operation,
        operation == Operation.REFUND ? "original-reference" : null,
        null,
        BigDecimal.TEN,
        "USD",
        "CARD",
        "{\"behavior\":\"" + behavior + "\"}",
        Map.of(),
        Map.of());
  }

  private static ProviderRequest request(Environment env) {
    return request(env, BigDecimal.TEN, "USD");
  }

  @Test
  void invalidMoneyIsRejectedBeforeAProviderRequestCanBeSent() {
    for (var amount : new String[] {"0", "-1", "1.001", "1000000000000000"})
      assertThrows(
          BusinessException.class,
          () -> request(Environment.SANDBOX, new BigDecimal(amount), "USD"));
    assertThrows(
        BusinessException.class, () -> request(Environment.SANDBOX, BigDecimal.ONE, "ZZZ"));
    assertThrows(
        BusinessException.class, () -> request(Environment.SANDBOX, new BigDecimal("1.1"), "JPY"));
    assertEquals(
        new BigDecimal("1.001"),
        request(Environment.SANDBOX, new BigDecimal("1.001"), "KWD").amount());
  }

  private static ProviderRequest request(Environment env, BigDecimal amount, String currency) {
    return new ProviderRequest(
        env,
        UUID.randomUUID(),
        UUID.randomUUID(),
        Operation.SALE,
        "original-reference",
        null,
        amount,
        currency,
        "CARD",
        null,
        Map.of(),
        Map.of("api_key", "test-secret-value"));
  }
}
