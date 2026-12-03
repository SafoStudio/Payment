package com.safostudio.payment.provider.repository;

import com.safostudio.payment.shared.security.DataScope;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class ProviderAccountRepository {
  private final JdbcTemplate jdbc;

  public record Account(
      UUID id,
      UUID providerId,
      String region,
      String status,
      boolean salesEnabled,
      boolean refundsEnabled,
      boolean statusEnabled,
      long version) {}

  public record Binding(
      UUID id,
      String verificationStatus,
      boolean salesEnabled,
      boolean refundsEnabled,
      boolean statusEnabled,
      long version) {}

  public List<Account> platformAccounts() {
    var s = DataScope.platform();
    return jdbc.query(
        "SELECT * FROM provider_accounts WHERE platform_entity_id=? AND environment=? ORDER BY id",
        (r, n) ->
            new Account(
                r.getObject("id", UUID.class),
                r.getObject("provider_id", UUID.class),
                r.getString("region"),
                r.getString("status"),
                r.getBoolean("sales_enabled"),
                r.getBoolean("refunds_enabled"),
                r.getBoolean("status_enabled"),
                r.getLong("version")),
        s.id(),
        s.environment().name());
  }

  /** Tenant-safe metadata deliberately omits root configuration and credentials. */
  public Optional<Binding> binding(UUID id) {
    var s = DataScope.tenant();
    return jdbc
        .query(
            "SELECT id,verification_status,sales_enabled,refunds_enabled,status_enabled,version FROM merchant_provider_accounts WHERE organization_id=? AND environment=? AND id=?",
            (r, n) ->
                new Binding(
                    r.getObject(1, UUID.class),
                    r.getString(2),
                    r.getBoolean(3),
                    r.getBoolean(4),
                    r.getBoolean(5),
                    r.getLong(6)),
            s.id(),
            s.environment().name(),
            id)
        .stream()
        .findFirst();
  }

  public List<Binding> bindings() {
    var s = DataScope.tenant();
    return jdbc.query(
        "SELECT id,verification_status,sales_enabled,refunds_enabled,status_enabled,version FROM merchant_provider_accounts WHERE organization_id=? AND environment=? ORDER BY id",
        (r, n) ->
            new Binding(
                r.getObject(1, UUID.class),
                r.getString(2),
                r.getBoolean(3),
                r.getBoolean(4),
                r.getBoolean(5),
                r.getLong(6)),
        s.id(),
        s.environment().name());
  }

  public UUID create(UUID provider, String region) {
    var s = DataScope.platform();
    UUID id = UUID.randomUUID();
    int count =
        jdbc.update(
            "INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region) SELECT ?,?,?,id,sandbox_only,? FROM providers WHERE id=?",
            id,
            s.id(),
            s.environment().name(),
            region,
            provider);
    if (count != 1) throw new IllegalArgumentException("Unknown catalog entry");
    return id;
  }

  public boolean update(
      UUID id, long version, String status, boolean sales, boolean refunds, boolean queryStatus) {
    var s = DataScope.platform();
    return jdbc.update(
            "UPDATE provider_accounts SET status=?,sales_enabled=?,refunds_enabled=?,status_enabled=?,version=version+1 WHERE platform_entity_id=? AND environment=? AND id=? AND version=?",
            status,
            sales,
            refunds,
            queryStatus,
            s.id(),
            s.environment().name(),
            id,
            version)
        == 1;
  }

  public boolean bump(UUID id, long version) {
    var s = DataScope.platform();
    return jdbc.update(
            "UPDATE provider_accounts SET version=version+1 WHERE platform_entity_id=? AND environment=? AND id=? AND version=?",
            s.id(),
            s.environment().name(),
            id,
            version)
        == 1;
  }
}
