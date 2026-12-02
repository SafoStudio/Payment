package com.safostudio.payment.provider.service;

import com.safostudio.payment.provider.adapter.ProviderAdapter;
import com.safostudio.payment.provider.adapter.ProviderAdapterRegistry;
import com.safostudio.payment.provider.adapter.ProviderRequest;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.domain.Provider;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProviderOperations {

  private final ProviderAdapterRegistry adapters;
  private final ProviderCredentialService credentials;

  public ProviderResult authorize(
      Provider provider, UUID paymentId, BigDecimal amount, String currency, String method) {
    return execute(
        provider, paymentId, paymentId, null, amount, currency, method, ProviderAdapter::authorize);
  }

  public ProviderResult refund(
      Provider provider,
      UUID paymentId,
      UUID refundId,
      String paymentReference,
      BigDecimal amount,
      String currency,
      String method) {
    return execute(
        provider,
        paymentId,
        refundId,
        paymentReference,
        amount,
        currency,
        method,
        ProviderAdapter::refund);
  }

  private ProviderResult execute(
      Provider provider,
      UUID paymentId,
      UUID operationId,
      String paymentReference,
      BigDecimal amount,
      String currency,
      String method,
      BiFunction<ProviderAdapter, ProviderRequest, ProviderResult> operation) {
    ProviderAdapter adapter = adapters.get(provider.getAdapterKey());
    ProviderRequest request =
        new ProviderRequest(
            paymentId,
            operationId,
            paymentReference,
            amount,
            currency,
            method,
            provider.getConfig(),
            Map.of(),
            credentials.getDecrypted(provider.getId()));
    try {
      return operation.apply(adapter, request);
    } catch (Exception e) {
      log.error("Adapter {} failed for operation {}", provider.getAdapterKey(), operationId, e);
      return ProviderResult.error("INTERNAL_ERROR", Map.of());
    }
  }
}
