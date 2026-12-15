package com.safostudio.payment.provider.service;

import com.safostudio.payment.ledger.audit.service.AuditLogService;
import com.safostudio.payment.organization.service.OrganizationAuthorization;
import com.safostudio.payment.provider.adapter.ProviderAdapterRegistry;
import com.safostudio.payment.provider.domain.ProviderCapability;
import com.safostudio.payment.provider.repository.ProviderAccountRepository;
import com.safostudio.payment.provider.repository.ProviderLifecycleRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ProviderService {
  private static final String OPERATION_REFUND = "REFUND";
  private static final String OPERATION_STATUS = "STATUS";
  private static final String VERIFICATION_VERIFIED = "VERIFIED";
  private final ProviderAccountRepository accounts;
  private final ProviderLifecycleRepository repository;
  private final ProviderAdapterRegistry adapters;
  private final OrganizationAuthorization authorization;
  private final ExecutionTransactions transactions;
  private final AuditLogService audit;

  @Value("${payment.platform.entity-id:10000000-0000-0000-0000-000000000001}")
  private UUID entityId;

  public record Selection(
      UUID bindingId, UUID providerAccountId, UUID platformEntityId, String adapterKey) {}

  public record MerchantCapability(
      String method,
      String currency,
      boolean salesEnabled,
      boolean refundsEnabled,
      boolean statusEnabled) {}

  public List<MerchantCapability> bindingCapabilities(UUID binding, boolean platform) {
    Supplier<List<MerchantCapability>> read =
        () ->
            repository.bindingCapabilities(binding).stream()
                .map(
                    c -> {
                      var adapter = adapters.get(c.adapterKey());
                      var env = ExecutionContexts.require().environment();
                      return new MerchantCapability(
                          c.method(),
                          c.currency(),
                          c.salesEnabled()
                              && adapter.supports(env, "SALE", c.method(), c.currency()),
                          c.refundsEnabled()
                              && adapter.supports(env, OPERATION_REFUND, c.method(), c.currency()),
                          c.statusEnabled()
                              && adapter.supports(env, OPERATION_STATUS, c.method(), c.currency()));
                    })
                .toList();
    return platform
        ? platform(Permissions.Platform.VERIFICATION_REVIEW, false, read)
        : tenant(Permissions.Organization.PROVIDER_CONNECTION_READ, false, read);
  }

  public List<ProviderLifecycleRepository.Catalog> catalog(boolean platform) {
    return platform
        ? platform(Permissions.Platform.PROVIDER_ACCOUNT_READ, false, repository::catalog)
        : tenant(Permissions.Organization.PROVIDER_CONNECTION_READ, false, repository::catalog);
  }

  public UUID createCatalog(String code, String adapter, boolean sandboxOnly) {
    return platform(
        Permissions.Platform.CATALOG_MANAGE,
        true,
        () -> {
          if (code == null || !code.matches("[A-Z][A-Z0-9_]{0,39}")) throw invalid();
          adapters.get(adapter);
          if ("mock".equals(adapter) && !sandboxOnly) throw invalid();
          UUID id = repository.createCatalog(code, adapter, sandboxOnly);
          audit.recordAction(id, "PROVIDER_CATALOG_CREATED");
          return id;
        });
  }

  public List<ProviderAccountRepository.Account> accounts() {
    return platform(Permissions.Platform.PROVIDER_ACCOUNT_READ, false, accounts::platformAccounts);
  }

  public UUID createAccount(UUID provider, String region) {
    return platform(
        Permissions.Platform.PROVIDER_ACCOUNT_MANAGE,
        true,
        () -> {
          if (region == null || !region.matches("[A-Z0-9_-]{1,40}")) throw invalid();
          var entry =
              repository.catalog().stream()
                  .filter(p -> p.id().equals(provider))
                  .findFirst()
                  .orElseThrow(ProviderService::invalid);
          if (entry.sandboxOnly()
              && ExecutionContexts.require().environment() != ExecutionContext.Environment.SANDBOX)
            throw invalid();
          adapters.get(entry.adapterKey());
          UUID id = accounts.create(provider, region);
          audit.recordAction(id, "PROVIDER_ACCOUNT_CREATED");
          return id;
        });
  }

  public boolean updateAccount(
      UUID id, long version, String status, boolean sales, boolean refunds, boolean queryStatus) {
    return platform(
        Permissions.Platform.PROVIDER_ACCOUNT_MANAGE,
        true,
        () -> {
          if (!Set.of("ACTIVE", "DISABLED").contains(status)) throw invalid();
          changed(accounts.update(id, version, status, sales, refunds, queryStatus));
          audit.recordAction(id, "PROVIDER_ACCOUNT_UPDATED");
          return true;
        });
  }

  public List<ProviderCapability> capabilities(UUID account) {
    return platform(
        Permissions.Platform.PROVIDER_ACCOUNT_READ, false, () -> repository.capabilities(account));
  }

  public boolean capability(UUID account, long version, ProviderCapability capability) {
    return platform(
        Permissions.Platform.PROVIDER_ACCOUNT_MANAGE,
        true,
        () -> {
          var root =
              accounts.platformAccounts().stream()
                  .filter(a -> a.id().equals(account))
                  .findFirst()
                  .orElseThrow(ProviderService::invalid);
          var provider =
              repository.catalog().stream()
                  .filter(p -> p.id().equals(root.providerId()))
                  .findFirst()
                  .orElseThrow(ProviderService::invalid);
          var adapter = adapters.get(provider.adapterKey());
          var env = ExecutionContexts.require().environment();
          if (capability.salesEnabled()
                  && !adapter.supports(env, "SALE", capability.method(), capability.currency())
              || capability.refundsEnabled()
                  && !adapter.supports(
                      env, OPERATION_REFUND, capability.method(), capability.currency())
              || capability.statusEnabled()
                  && !adapter.supports(
                      env, OPERATION_STATUS, capability.method(), capability.currency()))
            throw invalid();
          changed(accounts.bump(account, version));
          repository.capability(account, capability);
          audit.recordAction(account, "PROVIDER_CAPABILITY_UPDATED");
          return true;
        });
  }

  public Optional<ProviderAccountRepository.Binding> connection(UUID bindingId) {
    return tenant(
        Permissions.Organization.PROVIDER_CONNECTION_READ,
        false,
        () -> accounts.binding(bindingId));
  }

  public List<ProviderAccountRepository.Binding> connections() {
    return tenant(Permissions.Organization.PROVIDER_CONNECTION_READ, false, accounts::bindings);
  }

  public List<ProviderLifecycleRepository.Connection> requests(boolean platform) {
    return platform
        ? platform(Permissions.Platform.VERIFICATION_REVIEW, false, repository::requests)
        : tenant(Permissions.Organization.PROVIDER_CONNECTION_READ, false, repository::requests);
  }

  public UUID request(UUID provider) {
    return tenant(
        Permissions.Organization.PROVIDER_CONNECTION_REQUEST,
        true,
        () -> {
          var entry =
              repository.catalog().stream()
                  .filter(p -> p.id().equals(provider))
                  .findFirst()
                  .orElseThrow(ProviderService::invalid);
          if (entry.sandboxOnly()
              && ExecutionContexts.require().environment() != ExecutionContext.Environment.SANDBOX)
            throw invalid();
          UUID id = repository.request(entityId, provider);
          audit.recordAction(id, "PROVIDER_CONNECTION_REQUESTED");
          return id;
        });
  }

  public UUID bind(UUID request, UUID account) {
    return platform(
        Permissions.Platform.VERIFICATION_REVIEW,
        true,
        () -> {
          UUID id = repository.bind(request, account);
          audit.recordAction(id, "PROVIDER_CONNECTION_BOUND");
          return id;
        });
  }

  public List<ProviderLifecycleRepository.PlatformBinding> platformBindings() {
    return platform(Permissions.Platform.VERIFICATION_REVIEW, false, repository::platformBindings);
  }

  public boolean review(UUID id, long version, ProviderLifecycleRepository.BindingReview review) {
    return platform(
        Permissions.Platform.VERIFICATION_REVIEW, true, () -> applyReview(id, version, review));
  }

  private boolean applyReview(
      UUID id, long version, ProviderLifecycleRepository.BindingReview review) {
    validateReview(review);
    changed(repository.review(id, version, review));
    audit.recordAction(id, "PROVIDER_BINDING_REVIEWED");
    return true;
  }

  private static void validateReview(ProviderLifecycleRepository.BindingReview review) {
    validateReviewStatus(review);
    validateExternalReferences(review);
    validateVerifiedMerchant(review);
  }

  private static void validateReviewStatus(ProviderLifecycleRepository.BindingReview review) {
    if (!Set.of("PENDING", VERIFICATION_VERIFIED, "REJECTED").contains(review.verification())
        || (review.sales() && !VERIFICATION_VERIFIED.equals(review.verification())))
      throw invalid();
  }

  private static void validateExternalReferences(ProviderLifecycleRepository.BindingReview review) {
    if (invalidExternalReference(review.merchant())
        || invalidExternalReference(review.holder())
        || invalidExternalReference(review.balance())) throw invalid();
  }

  private static boolean invalidExternalReference(String reference) {
    return reference != null
        && (reference.length() > 255 || reference.chars().anyMatch(Character::isISOControl));
  }

  private static void validateVerifiedMerchant(ProviderLifecycleRepository.BindingReview review) {
    if (VERIFICATION_VERIFIED.equals(review.verification())
        && (review.merchant() == null || review.merchant().isBlank())) throw invalid();
  }

  public boolean bindingCapability(
      UUID id,
      long version,
      String method,
      String currency,
      boolean sales,
      boolean refunds,
      boolean status) {
    return platform(
        Permissions.Platform.VERIFICATION_REVIEW,
        true,
        () -> {
          validatePair(method, currency);
          changed(repository.bumpBinding(id, version));
          repository.bindingCapability(id, method, currency, sales, refunds, status);
          audit.recordAction(id, "MERCHANT_CAPABILITY_UPDATED");
          return true;
        });
  }

  /** Called for a specific existing binding; refunds/status never reroute a prior operation. */
  public Selection eligible(
      UUID binding, String operation, String method, String currency, BigDecimal amount) {
    return findEligible(binding, operation, method, currency, amount)
        .orElseThrow(
            () -> BusinessException.validationError("Binding is unavailable for this operation"));
  }

  /** Ineligible candidates must not mark a shared routing transaction rollback-only. */
  public Optional<Selection> findEligible(
      UUID binding, String operation, String method, String currency, BigDecimal amount) {
    String permission =
        switch (operation) {
          case "SALE" -> Permissions.Organization.ROUTING_READ;
          case OPERATION_REFUND -> Permissions.Organization.REFUND_REQUEST;
          case OPERATION_STATUS -> Permissions.Organization.PAYMENT_READ;
          default -> throw invalid();
        };
    return tenant(
        permission,
        false,
        () -> {
          validatePair(method, currency);
          validateOperationAmount(operation, amount, currency);
          return eligibleSelection(binding, operation, method, currency, amount);
        });
  }

  private static void validateOperationAmount(
      String operation, BigDecimal amount, String currency) {
    if (!OPERATION_STATUS.equals(operation)) new Money(amount, currency).positive();
  }

  private Optional<Selection> eligibleSelection(
      UUID binding, String operation, String method, String currency, BigDecimal amount) {
    var candidate =
        repository
            .eligibility(binding, operation, method, currency, amount)
            .filter(ProviderLifecycleRepository.Eligibility::eligible);
    if (candidate.isEmpty()) return Optional.empty();
    var eligibility = candidate.orElseThrow();
    return supportsOperation(eligibility.adapterKey(), operation, method, currency)
        ? Optional.of(
            new Selection(
                eligibility.bindingId(),
                eligibility.accountId(),
                eligibility.entityId(),
                eligibility.adapterKey()))
        : Optional.empty();
  }

  private boolean supportsOperation(
      String adapterKey, String operation, String method, String currency) {
    return adapters.adapterKeys().contains(adapterKey)
        && adapters
            .get(adapterKey)
            .supports(ExecutionContexts.require().environment(), operation, method, currency);
  }

  private <T> T tenant(String permission, boolean write, Supplier<T> action) {
    var c = ExecutionContexts.require();
    Supplier<T> guarded =
        () -> {
          authorization.require(c, c.organizationId(), permission, write);
          return action.get();
        };
    return write ? transactions.write(c, guarded) : transactions.read(c, guarded);
  }

  <T> T platform(String permission, boolean write, Supplier<T> action) {
    var c = ExecutionContexts.require();
    Supplier<T> guarded =
        () -> {
          if (!c.permissions().contains(permission))
            throw new AccessDeniedException("Access denied");
          repository.requirePlatform(permission);
          if (write
              && c.environment() == ExecutionContext.Environment.LIVE
              && c.actor() == ExecutionContext.Actor.USER
              && (c.authenticatedAt() == null
                  || c.authenticatedAt().isBefore(Instant.now().minus(Duration.ofMinutes(10)))))
            throw new AccessDeniedException("Recent authentication required");
          return action.get();
        };
    return write ? transactions.write(c, guarded) : transactions.read(c, guarded);
  }

  public static void validatePair(String method, String currency) {
    if (method == null
        || !method.matches("[A-Z_]{1,40}")
        || currency == null
        || !currency.matches("[A-Z]{3}")) throw invalid();
  }

  private static void changed(boolean changed) {
    if (!changed)
      throw BusinessException.validationError("Resource unavailable or version changed");
  }

  private static BusinessException invalid() {
    return BusinessException.validationError("Invalid provider configuration");
  }
}
