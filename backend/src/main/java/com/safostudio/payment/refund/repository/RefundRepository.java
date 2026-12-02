package com.safostudio.payment.refund.repository;

import com.safostudio.payment.shared.security.DataScope;
import java.math.BigDecimal;
import java.util.List;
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
public class RefundRepository {
  private final JdbcTemplate jdbc;

  public record Refund(
      UUID id, UUID paymentId, BigDecimal amount, String currency, String status) {}

  public List<Refund> forPayment(UUID payment) {
    var s = DataScope.tenant();
    return jdbc.query(
        "SELECT id,payment_id,amount,currency,status FROM refunds WHERE organization_id=? AND environment=? AND payment_id=? ORDER BY created_at DESC,id DESC",
        (r, n) ->
            new Refund(
                r.getObject(1, UUID.class),
                r.getObject(2, UUID.class),
                r.getBigDecimal(3),
                r.getString(4),
                r.getString(5)),
        s.id(),
        s.environment().name(),
        payment);
  }

  /** Copies immutable original account/currency refs; no caller-supplied replacement account. */
  public UUID insert(UUID payment, BigDecimal amount) {
    var s = DataScope.tenant();
    UUID id = UUID.randomUUID();
    int written =
        jdbc.update(
            "INSERT INTO refunds(id,organization_id,environment,payment_id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency,amount) SELECT ?,organization_id,environment,id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency,? FROM payments WHERE organization_id=? AND environment=? AND id=?",
            id,
            amount,
            s.id(),
            s.environment().name(),
            payment);
    if (written != 1) throw new AccessDeniedException("Payment unavailable");
    return id;
  }
}
