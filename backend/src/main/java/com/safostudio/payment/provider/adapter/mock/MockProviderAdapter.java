package com.safostudio.payment.provider.adapter.mock;

import com.safostudio.payment.provider.adapter.ProviderAdapter;
import com.safostudio.payment.provider.adapter.ProviderRequest;
import com.safostudio.payment.provider.adapter.ProviderResult;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class MockProviderAdapter implements ProviderAdapter {

  @Override
  public boolean supports(
      com.safostudio.payment.shared.security.ExecutionContext.Environment environment,
      String operation,
      String method,
      String currency) {
    return environment
            == com.safostudio.payment.shared.security.ExecutionContext.Environment.SANDBOX
        && java.util.Set.of("SALE", "REFUND", "STATUS").contains(operation)
        && REFERENCE_PREFIXES.containsKey(method)
        && java.util.Set.of("USD", "EUR").contains(currency);
  }

  private static final Map<String, String> REFERENCE_PREFIXES =
      Map.of("CARD", "mock-card", "BANK_TRANSFER", "mock-bank", "WALLET", "mock-wallet");

  @Override
  public String adapterKey() {
    return "mock";
  }

  @Override
  public ProviderResult authorize(ProviderRequest request) {
    return respond("authorize", request);
  }

  @Override
  public ProviderResult refund(ProviderRequest request) {
    return respond("refund", request);
  }

  @Override
  public ProviderResult status(ProviderRequest request) {
    if (request.paymentReference() == null || request.paymentReference().isBlank())
      return ProviderResult.error("REFERENCE_REQUIRED", Map.of());
    var result = respond("status", request);
    return result.isApproved()
        ? ProviderResult.approved(request.paymentReference(), Map.of("operation", "status"))
        : result;
  }

  private ProviderResult respond(String operation, ProviderRequest request) {
    if (request.environment()
        != com.safostudio.payment.shared.security.ExecutionContext.Environment.SANDBOX)
      throw new org.springframework.security.access.AccessDeniedException("Mock requires SANDBOX");
    String prefix = REFERENCE_PREFIXES.get(request.method());
    if (prefix == null) {
      return ProviderResult.error("UNSUPPORTED_METHOD", Map.of("method", request.method()));
    }
    return MockScenario.apply(
        prefix, operation, request.operationId(), MockScenario.parse(request.config()));
  }
}
