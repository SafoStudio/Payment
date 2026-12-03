package com.safostudio.payment.provider.adapter.mock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.provider.adapter.ProviderRequest;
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
    assertThrows(AccessDeniedException.class, () -> mock.authorize(request(Environment.LIVE)));
    assertThrows(AccessDeniedException.class, () -> mock.refund(request(Environment.LIVE)));
    assertThrows(AccessDeniedException.class, () -> mock.status(request(Environment.LIVE)));
  }

  @Test
  void repeatsOperationReferenceAndRedactsRequestsAndResults() {
    var request = request(Environment.SANDBOX);
    var first = mock.authorize(request);
    assertTrue(first.isApproved());
    assertEquals(first.providerReference(), mock.authorize(request).providerReference());
    assertEquals("original-reference", mock.status(request).providerReference());
    assertFalse(request.toString().contains("test-secret-value"));
    assertFalse(first.toString().contains(first.providerReference()));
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
        "original-reference",
        amount,
        currency,
        "CARD",
        null,
        Map.of(),
        Map.of("api_key", "test-secret-value"));
  }
}
