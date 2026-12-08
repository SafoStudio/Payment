package com.safostudio.payment.provider.adapter.mock;

import com.safostudio.payment.provider.adapter.ProviderAdapter;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class HttpMockProviderConfiguration {
  private final URI base;
  private final String checkoutPathPrefix;
  private final String operationsPathTemplate;
  private final HttpClient http =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(2))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  public HttpMockProviderConfiguration(
      @Value("${payment.mock-providers.base-url:http://127.0.0.1:18090}") URI base,
      @Value("${payment.mock-providers.checkout-path-prefix:/checkout/}") String checkoutPathPrefix,
      @Value("${payment.mock-providers.operations-path-template:/v1/%s/operations}")
          String operationsPathTemplate) {
    this.base = base;
    this.checkoutPathPrefix = checkoutPathPrefix;
    this.operationsPathTemplate = operationsPathTemplate;
  }

  @Bean
  ProviderAdapter atlasCardMock() {
    return adapter("atlas-card", Set.of("CARD"));
  }

  @Bean
  ProviderAdapter riverBankMock() {
    return adapter("river-bank", Set.of("BANK_TRANSFER"));
  }

  @Bean
  ProviderAdapter orbitWalletMock() {
    return adapter("orbit-wallet", Set.of("WALLET"));
  }

  @Bean
  ProviderAdapter summitPayMock() {
    return adapter("summit-pay", Set.of("CARD", "BANK_TRANSFER", "WALLET"));
  }

  private ProviderAdapter adapter(String key, Set<String> methods) {
    return new HttpMockProviderAdapter(
        key, methods, base, http, checkoutPathPrefix, operationsPathTemplate);
  }
}
