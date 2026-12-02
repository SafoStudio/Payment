package com.safostudio.payment.routing.repository;

import com.safostudio.payment.shared.security.DataScope;
import java.util.List;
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
        (r, n) ->
            new Rule(
                r.getObject("id", UUID.class),
                r.getObject("merchant_provider_account_id", UUID.class),
                r.getString("method"),
                r.getString("currency"),
                r.getInt("priority"),
                r.getBoolean("enabled"),
                r.getLong("version")),
        s.id(),
        s.environment().name(),
        method,
        currency);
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
