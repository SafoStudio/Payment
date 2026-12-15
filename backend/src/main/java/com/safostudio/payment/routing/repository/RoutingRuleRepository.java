package com.safostudio.payment.routing.repository;

import com.safostudio.payment.shared.security.DataScope;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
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
public class RoutingRuleRepository {
  private final JdbcTemplate jdbc;

  public record Rule(
      UUID id,
      UUID bindingId,
      String method,
      String currency,
      int priority,
      boolean enabled,
      long version) {}

  public List<Rule> list(String method, String currency) {
    var s = DataScope.tenant();
    return jdbc.query(
        "SELECT * FROM routing_rules WHERE organization_id=? AND environment=? AND method=? AND currency=? ORDER BY priority,id",
        RoutingRuleRepository::rule,
        s.id(),
        s.environment().name(),
        method,
        currency);
  }

  public Optional<Rule> firstEligibleSale(
      String method, String currency, BigDecimal amount, List<String> adapterKeys) {
    var scope = DataScope.tenant();
    return jdbc
        .query(
            """
        SELECT r.* FROM routing_rules r
        CROSS JOIN LATERAL provider_binding_eligibility(
          r.merchant_provider_account_id, 'SALE', r.method, r.currency, ?) e
        WHERE r.organization_id=? AND r.environment=? AND r.method=? AND r.currency=?
          AND r.enabled AND e.eligible AND e.adapter_key=ANY(?::text[])
        ORDER BY r.priority,r.id LIMIT 1
        """,
            RoutingRuleRepository::rule,
            amount,
            scope.id(),
            scope.environment().name(),
            method,
            currency,
            adapterKeys.toArray(String[]::new))
        .stream()
        .findFirst();
  }

  private static Rule rule(ResultSet row, int index) throws SQLException {
    return new Rule(
        row.getObject("id", UUID.class),
        row.getObject("merchant_provider_account_id", UUID.class),
        row.getString("method"),
        row.getString("currency"),
        row.getInt("priority"),
        row.getBoolean("enabled"),
        row.getLong("version"));
  }

  public UUID insert(UUID binding, String method, String currency, int priority) {
    var s = DataScope.tenant();
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO routing_rules(id,organization_id,environment,merchant_provider_account_id,method,currency,priority) VALUES(?,?,?,?,?,?,?)",
        id,
        s.id(),
        s.environment().name(),
        binding,
        method,
        currency,
        priority);
    return id;
  }

  public boolean update(UUID id, long version, int priority, boolean enabled) {
    var s = DataScope.tenant();
    return jdbc.update(
            "UPDATE routing_rules SET priority=?,enabled=?,version=version+1 WHERE organization_id=? AND environment=? AND id=? AND version=?",
            priority,
            enabled,
            s.id(),
            s.environment().name(),
            id,
            version)
        == 1;
  }

  public boolean delete(UUID id, long version) {
    var s = DataScope.tenant();
    return jdbc.update(
            "DELETE FROM routing_rules WHERE organization_id=? AND environment=? AND id=? AND version=?",
            s.id(),
            s.environment().name(),
            id,
            version)
        == 1;
  }
}
