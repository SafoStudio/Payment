package com.safostudio.payment.provider.adapter.mock;

import com.safostudio.payment.provider.adapter.ProviderAdapter;
import com.safostudio.payment.provider.adapter.ProviderRequest;
import com.safostudio.payment.provider.adapter.ProviderResult;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class MockProviderAdapter implements ProviderAdapter {

  private static final Map<String, String> REFERENCE_PREFIXES =
      Map.of("CARD", "mock-card", "BANK_TRANSFER", "mock-bank", "WALLET", "mock-wallet");

  @Override
  public String adapterKey() {
    return "mock";
  }

  @Override
  public Set<String> legacyKeys() {
    return Set.copyOf(REFERENCE_PREFIXES.values());
  }

  @Override
  public ProviderResult authorize(ProviderRequest request) {
    return respond("authorize", request);
  }

  @Override
  public ProviderResult refund(ProviderRequest request) {
    return respond("refund", request);
  }

  private ProviderResult respond(String operation, ProviderRequest request) {
    String prefix = REFERENCE_PREFIXES.get(request.method());
    if (prefix == null) {
      return ProviderResult.error("UNSUPPORTED_METHOD", Map.of("method", request.method()));
    }
    return MockScenario.apply(
        prefix, operation, request.operationId(), MockScenario.parse(request.config()));
  }
}
