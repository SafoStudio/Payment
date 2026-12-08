package com.safostudio.payment.provider.api;

import com.safostudio.payment.provider.domain.ProviderCapability;
import com.safostudio.payment.provider.repository.ProviderAccountRepository;
import com.safostudio.payment.provider.repository.ProviderLifecycleRepository;
import com.safostudio.payment.provider.repository.ProviderSecretRepository;
import com.safostudio.payment.provider.service.ProviderSecrets;
import com.safostudio.payment.provider.service.ProviderService;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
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
public class ProviderController {
  private static final Pattern DECIMAL_PATTERN =
      Pattern.compile("(?-U)\\d{1,15}(?:\\.\\d{1,4})?");

  private final ProviderService providers;
  private final ProviderSecrets secrets;

  @QueryMapping
  public List<ProviderService.MerchantCapability> providerConnectionCapabilities(
      @Argument UUID bindingId, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> providers.bindingCapabilities(bindingId, false));
  }

  @QueryMapping
  public List<ProviderService.MerchantCapability> platformMerchantProviderCapabilities(
      @Argument UUID bindingId, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> providers.bindingCapabilities(bindingId, true));
  }

  public record AccountUpdate(
      UUID id,
      long expectedVersion,
      String status,
      boolean salesEnabled,
      boolean refundsEnabled,
      boolean statusEnabled) {}

  public record CapabilityInput(
      UUID accountId,
      long expectedVersion,
      String method,
      String currency,
      boolean salesEnabled,
      boolean refundsEnabled,
      boolean statusEnabled,
      String minAmount,
      String maxAmount) {}

  public record BindingReview(
      UUID id,
      long expectedVersion,
      String verificationStatus,
      String externalMerchantRef,
      String externalAccountHolderRef,
      String externalBalanceRef,
      boolean salesEnabled,
      boolean refundsEnabled,
      boolean statusEnabled) {}

  public record MerchantCapabilityInput(
      UUID bindingId,
      long expectedVersion,
      String method,
      String currency,
      boolean salesEnabled,
      boolean refundsEnabled,
      boolean statusEnabled) {}

  @QueryMapping
  public List<ProviderLifecycleRepository.Catalog> providerCatalog(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> providers.catalog(false));
  }

  @QueryMapping
  public List<ProviderLifecycleRepository.Catalog> platformProviderCatalog(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> providers.catalog(true));
  }

  @QueryMapping
  public List<ProviderAccountRepository.Account> platformProviderAccounts(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, providers::accounts);
  }

  @QueryMapping
  public List<ProviderCapability> platformProviderCapabilities(
      @Argument UUID accountId, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> providers.capabilities(accountId));
  }

  @QueryMapping
  public List<ProviderAccountRepository.Binding> providerConnections(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, providers::connections);
  }

  @QueryMapping
  public List<ProviderLifecycleRepository.Connection> providerConnectionRequests(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> providers.requests(false));
  }

  @QueryMapping
  public List<ProviderLifecycleRepository.Connection> platformConnectionRequests(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> providers.requests(true));
  }

  @QueryMapping
  public List<ProviderLifecycleRepository.PlatformBinding> platformProviderBindings(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, providers::platformBindings);
  }

  @QueryMapping
  public List<ProviderSecretRepository.Metadata> providerSecretMetadata(
      @Argument UUID accountId, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> secrets.metadata(accountId));
  }

  @MutationMapping
  public UUID requestProviderConnection(
      @Argument UUID providerId, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> providers.request(providerId));
  }

  @MutationMapping
  public UUID createProviderCatalogEntry(
      @Argument String code,
      @Argument String adapterKey,
      @Argument boolean sandboxOnly,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> providers.createCatalog(code, adapterKey, sandboxOnly));
  }

  @MutationMapping
  public UUID createPlatformProviderAccount(
      @Argument UUID providerId,
      @Argument String region,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> providers.createAccount(providerId, region));
  }

  @MutationMapping
  public boolean updatePlatformProviderAccount(
      @Argument AccountUpdate input, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext,
        () ->
            providers.updateAccount(
                input.id(),
                input.expectedVersion(),
                input.status(),
                input.salesEnabled(),
                input.refundsEnabled(),
                input.statusEnabled()));
  }

  @MutationMapping
  public boolean setPlatformProviderCapability(
      @Argument CapabilityInput input, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext,
        () -> {
          try {
            return providers.capability(
                input.accountId(),
                input.expectedVersion(),
                new ProviderCapability(
                    input.method(),
                    input.currency(),
                    input.salesEnabled(),
                    input.refundsEnabled(),
                    input.statusEnabled(),
                    decimal(input.minAmount()),
                    decimal(input.maxAmount())));
          } catch (IllegalArgumentException invalid) {
            throw BusinessException.validationError("Invalid capability limits");
          }
        });
  }

  @MutationMapping
  public UUID bindProviderConnection(
      @Argument UUID requestId,
      @Argument UUID accountId,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> providers.bind(requestId, accountId));
  }

  @MutationMapping
  public boolean reviewProviderBinding(
      @Argument BindingReview input, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext,
        () ->
            providers.review(
                input.id(),
                input.expectedVersion(),
                new ProviderLifecycleRepository.BindingReview(
                    input.verificationStatus(),
                    input.externalMerchantRef(),
                    input.externalAccountHolderRef(),
                    input.externalBalanceRef(),
                    input.salesEnabled(),
                    input.refundsEnabled(),
                    input.statusEnabled())));
  }

  @MutationMapping
  public boolean setMerchantProviderCapability(
      @Argument MerchantCapabilityInput input, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext,
        () ->
            providers.bindingCapability(
                input.bindingId(),
                input.expectedVersion(),
                input.method(),
                input.currency(),
                input.salesEnabled(),
                input.refundsEnabled(),
                input.statusEnabled()));
  }

  @MutationMapping
  public boolean rotateProviderSecret(
      @Argument ProviderSecrets.RotateInput input,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> secrets.rotate(input));
  }

  @MutationMapping
  public boolean revokeProviderSecret(
      @Argument UUID accountId,
      @Argument String name,
      @Argument long expectedVersion,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> secrets.revoke(accountId, name, expectedVersion));
  }

  @MutationMapping
  public int reencryptProviderSecrets(
      @Argument UUID accountId, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> secrets.reencrypt(accountId));
  }

  private static BigDecimal decimal(String value) {
    if (value == null || !DECIMAL_PATTERN.matcher(value).matches())
      throw BusinessException.validationError("Invalid decimal amount");
    return new BigDecimal(value);
  }
}
