package com.safostudio.payment.merchant.api;

import com.safostudio.payment.merchant.repository.MerchantWebhookRepository;
import com.safostudio.payment.merchant.service.MerchantWebhooks;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.ContextValue;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

@Controller
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class MerchantWebhookController {
  private final MerchantWebhooks webhooks;

  @QueryMapping
  public List<MerchantWebhookRepository.Endpoint> merchantWebhookEndpoints(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, webhooks::endpoints);
  }

  @QueryMapping
  public MerchantWebhooks.Page merchantWebhookDeliveries(
      @Argument String after, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> webhooks.deliveries(after));
  }

  @QueryMapping
  public List<MerchantWebhookRepository.Attempt> merchantWebhookAttempts(
      @Argument UUID deliveryId, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> webhooks.attempts(deliveryId));
  }

  @MutationMapping
  public MerchantWebhooks.Issued createMerchantWebhook(
      @Argument String url,
      @Argument List<String> subscriptions,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> webhooks.create(url, subscriptions));
  }

  @MutationMapping
  public MerchantWebhooks.Issued rotateMerchantWebhook(
      @Argument UUID id,
      @Argument String version,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> webhooks.rotate(id, version(version)));
  }

  @MutationMapping
  public MerchantWebhookRepository.Endpoint configureMerchantWebhook(
      @Argument UUID id,
      @Argument String version,
      @Argument boolean enabled,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> webhooks.configure(id, version(version), enabled));
  }

  @MutationMapping
  public boolean replayMerchantWebhook(
      @Argument UUID deliveryId, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> webhooks.replay(deliveryId));
  }

  private static long version(String value) {
    try {
      long parsed = Long.parseLong(value);
      if (parsed < 0) throw new NumberFormatException();
      return parsed;
    } catch (RuntimeException invalid) {
      throw com.safostudio.payment.shared.exception.BusinessException.validationError(
          "Invalid webhook version");
    }
  }
}
