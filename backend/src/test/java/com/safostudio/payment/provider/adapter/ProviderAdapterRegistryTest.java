package com.safostudio.payment.provider.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class ProviderAdapterRegistryTest {
  @Test
  void rejectsNetworkCallsBeforeInvokingAdapterWhenATransactionIsActive() {
    var delegate = new CountingAdapter();
    var adapter = new ProviderAdapterRegistry(List.of(delegate)).get("counting");
    try {
      TransactionSynchronizationManager.setActualTransactionActive(true);
      assertTrue(adapter.supports(Environment.SANDBOX, "SALE", "CARD", "USD"));
      assertThrows(IllegalStateException.class, () -> adapter.initiate(null));
      assertThrows(IllegalStateException.class, () -> adapter.refund(null));
      assertThrows(IllegalStateException.class, () -> adapter.status(null));
      assertEquals(0, delegate.calls);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  @Test
  void callsAdapterOnceOutsideTransactionAndPreservesItsResult() {
    var delegate = new CountingAdapter();
    var registry = new ProviderAdapterRegistry(List.of(delegate));
    var adapter = registry.get("counting");
    assertEquals(List.of("counting"), registry.adapterKeys());
    assertEquals(ProviderResult.unknown("SIMULATED"), adapter.initiate(null));
    assertEquals(ProviderResult.unknown("SIMULATED"), adapter.refund(null));
    assertEquals(ProviderResult.unknown("SIMULATED"), adapter.status(null));
    assertEquals(3, delegate.calls);
    assertThrows(
        IllegalStateException.class,
        () -> new ProviderAdapterRegistry(List.of(delegate, delegate)));
  }

  private static final class CountingAdapter implements ProviderAdapter {
    private int calls;

    @Override
    public String adapterKey() {
      return "counting";
    }

    @Override
    public boolean supports(
        Environment environment, String operation, String method, String currency) {
      return true;
    }

    @Override
    public ProviderResult initiate(ProviderRequest request) {
      calls++;
      return ProviderResult.unknown("SIMULATED");
    }

    @Override
    public ProviderResult refund(ProviderRequest request) {
      return initiate(request);
    }

    @Override
    public ProviderResult status(ProviderRequest request) {
      return initiate(request);
    }
  }
}
