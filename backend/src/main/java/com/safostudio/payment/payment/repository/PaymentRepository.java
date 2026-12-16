package com.safostudio.payment.payment.repository;

import com.safostudio.payment.payment.domain.Payment;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.DataScope;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class PaymentRepository {
  private final JdbcTemplate jdbc;
  private static final RowMapper<Payment> ROW =
      (r, n) ->
          new Payment(
              r.getObject("id", UUID.class),
              r.getObject("organization_id", UUID.class),
              r.getString("environment"),
              r.getObject("merchant_provider_account_id", UUID.class),
              r.getObject("platform_entity_id", UUID.class),
              r.getObject("provider_account_id", UUID.class),
              r.getBigDecimal("amount"),
              r.getString("currency"),
              r.getString("status"),
              r.getLong("version"),
              r.getTimestamp("created_at").toInstant());

  public Optional<Payment> find(UUID id) {
    var s = DataScope.tenant();
    return jdbc
        .query(
            "SELECT * FROM payments WHERE organization_id=? AND environment=? AND id=?",
            ROW,
            s.id(),
            s.environment().name(),
            id)
        .stream()
        .findFirst();
  }

  public List<Payment> findAll(Collection<UUID> ids) {
    var s = DataScope.tenant();
    if (ids.isEmpty()) return List.of();
    return new NamedParameterJdbcTemplate(jdbc)
        .query(
            "SELECT * FROM payments WHERE organization_id=:org AND environment=:env AND id IN (:ids) ORDER BY created_at DESC,id DESC",
            Map.of("org", s.id(), "env", s.environment().name(), "ids", ids),
            ROW);
  }

  public List<Payment> page(int limit, DataScope.Cursor after) {
    var s = DataScope.tenant();
    if (limit < 1 || limit > 100) throw new IllegalArgumentException("Limit must be 1..100");
    if (after != null) after.require("payments");
    return jdbc.query(
        "SELECT * FROM payments WHERE organization_id=? AND environment=? AND (?::timestamptz IS NULL OR (created_at,id)<(?::timestamptz,?::uuid)) ORDER BY created_at DESC,id DESC LIMIT ?",
        ROW,
        s.id(),
        s.environment().name(),
        after == null ? null : Timestamp.from(after.createdAt()),
        after == null ? null : Timestamp.from(after.createdAt()),
        after == null ? null : after.id(),
        limit);
  }

  public UUID insert(UUID binding, BigDecimal amount, String currency) {
    var s = DataScope.tenant();
    var money = new Money(amount, currency).positive();
    UUID id = UUID.randomUUID();
    int written =
        jdbc.update(
            "INSERT INTO payments(id,organization_id,environment,merchant_provider_account_id,platform_entity_id,provider_account_id,amount,currency) SELECT ?,organization_id,environment,id,platform_entity_id,provider_account_id,?,? FROM merchant_provider_accounts WHERE organization_id=? AND environment=? AND id=?",
            id,
            money.amount(),
            money.currency(),
            s.id(),
            s.environment().name(),
            binding);
    if (written != 1)
      throw new org.springframework.security.access.AccessDeniedException("Binding unavailable");
    return id;
  }
}
