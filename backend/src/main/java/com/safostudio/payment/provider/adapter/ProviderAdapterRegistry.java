package com.safostudio.payment.provider.adapter;

import com.safostudio.payment.shared.exception.BusinessException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class ProviderAdapterRegistry {

  private final Map<String, ProviderAdapter> adapters;
  private final List<String> adapterKeys;

  public ProviderAdapterRegistry(List<ProviderAdapter> adapterList) {
    Map<String, ProviderAdapter> registered = new HashMap<>();
    for (ProviderAdapter adapter : adapterList) {
      register(registered, adapter.adapterKey(), adapter);
      for (String key : adapter.legacyKeys()) {
        register(registered, key, adapter);
      }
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
}
