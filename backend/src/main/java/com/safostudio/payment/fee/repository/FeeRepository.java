package com.safostudio.payment.fee.repository;

import com.safostudio.payment.shared.security.DataScope;
import java.math.BigDecimal;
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
public class FeeRepository {
  private final JdbcTemplate jdbc;

  public record AppliedFee(
      UUID id,
      UUID agreementId,
      UUID journalId,
      BigDecimal amount,
      String currency,
      String ruleSnapshot) {}

  public record Agreement(
      UUID id, String currency, BigDecimal fixedAmount, BigDecimal percentage, long version) {}

  public List<Agreement> agreements(String currency) {
    var s = DataScope.tenant();
    return jdbc.query(
        "SELECT id,currency,fixed_amount,percentage,version FROM fee_agreements WHERE organization_id=? AND environment=? AND currency=? ORDER BY id",
        (r, n) ->
            new Agreement(
                r.getObject(1, UUID.class),
                r.getString(2),
                r.getBigDecimal(3),
                r.getBigDecimal(4),
                r.getLong(5)),
        s.id(),
        s.environment().name(),
        currency);
  }

  public List<AppliedFee> forPayment(UUID payment) {
    var s = DataScope.tenant();
    return jdbc.query(
        "SELECT f.id,f.agreement_id,a.journal_id,f.amount,f.currency,f.rule_snapshot::text FROM fees f LEFT JOIN funding_fee_applications a ON a.fee_id=f.id AND a.organization_id=f.organization_id AND a.environment=f.environment WHERE f.organization_id=? AND f.environment=? AND f.payment_id=? ORDER BY f.created_at,f.id",
        (r, n) ->
            new AppliedFee(
                r.getObject(1, UUID.class),
                r.getObject(2, UUID.class),
                r.getObject(3, UUID.class),
                r.getBigDecimal(4),
                r.getString(5),
                r.getString(6)),
        s.id(),
        s.environment().name(),
        payment);
  }
}
