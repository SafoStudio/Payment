package com.safostudio.payment.provider.repository;

import com.safostudio.payment.provider.domain.ProviderCapability;
import com.safostudio.payment.shared.security.DataScope;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class ProviderLifecycleRepository {
  private final JdbcTemplate jdbc;

  public record Catalog(UUID id, String code, String adapterKey, boolean sandboxOnly) {}

  public record Connection(
      UUID id, UUID organizationId, UUID providerId, String status, UUID bindingId, long version) {}

  public record PlatformBinding(
      UUID id,
      UUID organizationId,
      UUID providerAccountId,
      String verificationStatus,
      String externalMerchantRef,
      String externalAccountHolderRef,
      String externalBalanceRef,
      boolean salesEnabled,
      boolean refundsEnabled,
      boolean statusEnabled,
      long version) {}

  public record Eligibility(
      UUID bindingId, UUID accountId, UUID entityId, String adapterKey, boolean eligible) {}

  public record BindingCapability(
      String method,
      String currency,
      String adapterKey,
      boolean salesEnabled,
      boolean refundsEnabled,
      boolean statusEnabled) {}

  public record BindingReview(
      String verification,
      String merchant,
      String holder,
      String balance,
      boolean sales,
      boolean refunds,
      boolean status) {}

  public List<BindingCapability> bindingCapabilities(UUID binding) {
    DataScope.current();
    return jdbc.query(
        "SELECT * FROM provider_binding_capabilities(?)",
        (r, n) ->
            new BindingCapability(
                r.getString(1),
                r.getString(2),
                r.getString(3),
                r.getBoolean(4),
                r.getBoolean(5),
                r.getBoolean(6)),
        binding);
  }

  public void requirePlatform(String permission) {
    var s = DataScope.platform();
    if (!Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT platform_allowed(?,?,?)",
            Boolean.class,
            s.id(),
            s.environment().name(),
            permission))) throw new AccessDeniedException("Access denied");
  }

  public List<Catalog> catalog() {
    return jdbc.query(
        "SELECT id,code,adapter_key,sandbox_only FROM providers ORDER BY code",
        (r, n) ->
            new Catalog(
                r.getObject(1, UUID.class), r.getString(2), r.getString(3), r.getBoolean(4)));
  }

  public UUID createCatalog(String code, String adapter, boolean sandboxOnly) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO providers(id,code,adapter_key,sandbox_only) VALUES(?,?,?,?)",
        id,
        code,
        adapter,
        sandboxOnly);
    return id;
  }

  public void capability(UUID account, ProviderCapability c) {
    var s = DataScope.platform();
    jdbc.update(
        "INSERT INTO provider_account_capabilities(platform_entity_id,environment,provider_account_id,method,currency,sales_enabled,refunds_enabled,status_enabled,min_amount,max_amount) VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(platform_entity_id,environment,provider_account_id,method,currency) DO UPDATE SET sales_enabled=excluded.sales_enabled,refunds_enabled=excluded.refunds_enabled,status_enabled=excluded.status_enabled,min_amount=excluded.min_amount,max_amount=excluded.max_amount",
        s.id(),
        s.environment().name(),
        account,
        c.method(),
        c.currency(),
        c.salesEnabled(),
        c.refundsEnabled(),
        c.statusEnabled(),
        c.minAmount(),
        c.maxAmount());
  }

  public List<ProviderCapability> capabilities(UUID account) {
    var s = DataScope.platform();
    return jdbc.query(
        "SELECT * FROM provider_account_capabilities WHERE platform_entity_id=? AND environment=? AND provider_account_id=? ORDER BY method,currency",
        (r, n) ->
            new ProviderCapability(
                r.getString("method"),
                r.getString("currency"),
                r.getBoolean("sales_enabled"),
                r.getBoolean("refunds_enabled"),
                r.getBoolean("status_enabled"),
                r.getBigDecimal("min_amount"),
                r.getBigDecimal("max_amount")),
        s.id(),
        s.environment().name(),
        account);
  }

  public UUID request(UUID entity, UUID provider) {
    var s = DataScope.tenant();
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO provider_connection_requests(id,organization_id,platform_entity_id,environment,provider_id) VALUES(?,?,?,?,?)",
        id,
        s.id(),
        entity,
        s.environment().name(),
        provider);
    return id;
  }

  public List<Connection> requests() {
    var s = DataScope.current();
    String column =
        s.kind() == com.safostudio.payment.shared.security.ExecutionContext.Scope.PLATFORM
            ? "platform_entity_id"
            : "organization_id";
    return jdbc.query(
        "SELECT id,organization_id,provider_id,status,binding_id,version FROM provider_connection_requests WHERE "
            + column
            + "=? AND environment=? ORDER BY created_at,id LIMIT 500",
        (r, n) ->
            new Connection(
                r.getObject(1, UUID.class),
                r.getObject(2, UUID.class),
                r.getObject(3, UUID.class),
                r.getString(4),
                r.getObject(5, UUID.class),
                r.getLong(6)),
        s.id(),
        s.environment().name());
  }

  public UUID bind(UUID request, UUID account) {
    DataScope.platform();
    return jdbc.queryForObject("SELECT bind_provider_request(?,?)", UUID.class, request, account);
  }

  public List<PlatformBinding> platformBindings() {
    var s = DataScope.platform();
    return jdbc.query(
        "SELECT * FROM merchant_provider_accounts WHERE platform_entity_id=? AND environment=? ORDER BY id LIMIT 500",
        (r, n) ->
            new PlatformBinding(
                r.getObject("id", UUID.class),
                r.getObject("organization_id", UUID.class),
                r.getObject("provider_account_id", UUID.class),
                r.getString("verification_status"),
                r.getString("external_merchant_ref"),
                r.getString("external_account_holder_ref"),
                r.getString("external_balance_ref"),
                r.getBoolean("sales_enabled"),
                r.getBoolean("refunds_enabled"),
                r.getBoolean("status_enabled"),
                r.getLong("version")),
        s.id(),
        s.environment().name());
  }

  public boolean review(UUID id, long version, BindingReview review) {
    var s = DataScope.platform();
    return jdbc.update(
            "UPDATE merchant_provider_accounts SET verification_status=?,external_merchant_ref=?,external_account_holder_ref=?,external_balance_ref=?,sales_enabled=?,refunds_enabled=?,status_enabled=?,version=version+1 WHERE platform_entity_id=? AND environment=? AND id=? AND version=?",
            review.verification(),
            review.merchant(),
            review.holder(),
            review.balance(),
            review.sales(),
            review.refunds(),
            review.status(),
            s.id(),
            s.environment().name(),
            id,
            version)
        == 1;
  }

  public boolean bumpBinding(UUID id, long version) {
    var s = DataScope.platform();
    return jdbc.update(
            "UPDATE merchant_provider_accounts SET version=version+1 WHERE platform_entity_id=? AND environment=? AND id=? AND version=?",
            s.id(),
            s.environment().name(),
            id,
            version)
        == 1;
  }

  public void bindingCapability(
      UUID id, String method, String currency, boolean sales, boolean refunds, boolean status) {
    var s = DataScope.platform();
    int count =
        jdbc.update(
            "INSERT INTO merchant_provider_capabilities(organization_id,environment,merchant_provider_account_id,method,currency,sales_enabled,refunds_enabled,status_enabled) SELECT organization_id,environment,id,?,?,?,?,? FROM merchant_provider_accounts WHERE platform_entity_id=? AND environment=? AND id=? ON CONFLICT(organization_id,environment,merchant_provider_account_id,method,currency) DO UPDATE SET sales_enabled=excluded.sales_enabled,refunds_enabled=excluded.refunds_enabled,status_enabled=excluded.status_enabled",
            method,
            currency,
            sales,
            refunds,
            status,
            s.id(),
            s.environment().name(),
            id);
    if (count != 1) throw new AccessDeniedException("Access denied");
  }

  public Optional<Eligibility> eligibility(
      UUID binding, String operation, String method, String currency, BigDecimal amount) {
    DataScope.tenant();
    return jdbc
        .query(
            "SELECT * FROM provider_binding_eligibility(?,?,?,?,?)",
            (r, n) ->
                new Eligibility(
                    r.getObject(1, UUID.class),
                    r.getObject(2, UUID.class),
                    r.getObject(3, UUID.class),
                    r.getString(4),
                    r.getBoolean(5)),
            binding,
            operation,
            method,
            currency,
            amount)
        .stream()
        .findFirst();
  }
}
