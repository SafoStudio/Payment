package com.safostudio.payment.provider.api;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("payment.mock-webhooks")
public record MockWebhookSettings(boolean enabled, List<Binding> bindings) {
  public MockWebhookSettings {
    bindings = bindings == null ? List.of() : List.copyOf(bindings);
    if (enabled && bindings.isEmpty())
      throw new IllegalArgumentException("Explicit mock webhook bindings required");
    if (bindings.stream().map(Binding::accountId).distinct().count() != bindings.size())
      throw new IllegalArgumentException("Duplicate mock webhook binding");
  }

  public record Binding(
      UUID accountId,
      String provider,
      UUID platformEntityId,
      UUID serviceId,
      UUID grantId,
      long grantVersion) {
    public Binding {
      if (accountId == null
          || platformEntityId == null
          || serviceId == null
          || grantId == null
          || grantVersion < 0
          || provider == null
          || !Set.of("atlas-card", "river-bank", "orbit-wallet", "summit-pay").contains(provider))
        throw new IllegalArgumentException("Invalid trusted mock webhook binding");
    }
  }
}
