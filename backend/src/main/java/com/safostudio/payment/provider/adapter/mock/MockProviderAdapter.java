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
  public ProviderResult initiate(ProviderRequest request) {
    requireOperation(request, ProviderRequest.Operation.SALE);
    return respond(request, false);
  }

  @Override
  public ProviderResult refund(ProviderRequest request) {
    requireOperation(request, ProviderRequest.Operation.REFUND);
    if (request.paymentReference() == null || request.paymentReference().isBlank())
      return new ProviderResult(
          ProviderResult.Outcome.VALIDATION_REJECTED, null, "REFERENCE_REQUIRED");
    return respond(request, false);
  }

  @Override
  public ProviderResult status(ProviderRequest request) {
    return respond(request, true);
  }

  private void requireOperation(ProviderRequest request, ProviderRequest.Operation operation) {
    requireSandbox(request);
    if (request.operation() != operation)
      throw new IllegalArgumentException("Provider operation mismatch");
  }

  private void requireSandbox(ProviderRequest request) {
    if (request.environment()
        != com.safostudio.payment.shared.security.ExecutionContext.Environment.SANDBOX)
      throw new org.springframework.security.access.AccessDeniedException("Mock requires SANDBOX");
  }

  private ProviderResult respond(ProviderRequest request, boolean query) {
    requireSandbox(request);
    String prefix = REFERENCE_PREFIXES.get(request.method());
    if (prefix == null) {
      return new ProviderResult(
          ProviderResult.Outcome.CONFIGURATION_ERROR, null, "UNSUPPORTED_METHOD");
    }
    if (!java.util.Set.of("USD", "EUR").contains(request.currency()))
      return new ProviderResult(
          ProviderResult.Outcome.CONFIGURATION_ERROR, null, "UNSUPPORTED_CURRENCY");
    var behavior = MockScenario.parse(request.config());
    if (query && behavior == MockScenario.Behavior.TIMEOUT)
      behavior = MockScenario.Behavior.SUCCESS;
    if (query && behavior == MockScenario.Behavior.TRANSIENT)
      return ProviderResult.unknown("MOCK_OPERATION_NOT_FOUND");
    return MockScenario.apply(
        prefix,
        request.operation().name().toLowerCase(java.util.Locale.ROOT),
        request.operationId(),
        behavior);
  }
}
