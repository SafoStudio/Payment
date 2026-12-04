package com.safostudio.payment.provider.adapter;

import com.safostudio.payment.shared.exception.BusinessException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public class ProviderAdapterRegistry {

  private final Map<String, ProviderAdapter> adapters;
  private final List<String> adapterKeys;

  public ProviderAdapterRegistry(List<ProviderAdapter> adapterList) {
    Map<String, ProviderAdapter> registered = new HashMap<>();
    for (ProviderAdapter adapter : adapterList) {
      register(registered, adapter.adapterKey(), new OutsideTransactionAdapter(adapter));
    }
    this.adapters = Map.copyOf(registered);
    this.adapterKeys = adapterList.stream().map(ProviderAdapter::adapterKey).sorted().toList();
  }

  public List<String> adapterKeys() {
    return adapterKeys;
  }

  private static void register(
      Map<String, ProviderAdapter> adapters, String key, ProviderAdapter adapter) {
    if (adapters.putIfAbsent(key, adapter) != null) {
      throw new IllegalStateException("Duplicate provider adapter key: " + key);
    }
  }

  public ProviderAdapter get(String adapterKey) {
    ProviderAdapter adapter = adapterKey == null ? null : adapters.get(adapterKey);
    if (adapter == null) {
      throw BusinessException.validationError("Unknown provider adapter: " + adapterKey);
    }
    return adapter;
  }

  /** Eligibility checks are local; provider I/O must never run under business-row locks. */
  private record OutsideTransactionAdapter(ProviderAdapter delegate) implements ProviderAdapter {
    @Override
    public String adapterKey() {
      return delegate.adapterKey();
    }

    @Override
    public boolean supports(
        com.safostudio.payment.shared.security.ExecutionContext.Environment environment,
        String operation,
        String method,
        String currency) {
      return delegate.supports(environment, operation, method, currency);
    }

    @Override
    public ProviderResult initiate(ProviderRequest request) {
      requireNoTransaction();
      return delegate.initiate(request);
    }

    @Override
    public ProviderResult refund(ProviderRequest request) {
      requireNoTransaction();
      return delegate.refund(request);
    }

    @Override
    public ProviderResult status(ProviderRequest request) {
      requireNoTransaction();
      return delegate.status(request);
    }

    private void requireNoTransaction() {
      if (TransactionSynchronizationManager.isActualTransactionActive())
        throw new IllegalStateException("Provider I/O requires a committed dispatch transaction");
    }
  }
}
