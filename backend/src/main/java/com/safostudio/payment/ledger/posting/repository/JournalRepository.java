package com.safostudio.payment.ledger.posting.repository;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.DataScope;
import java.time.Instant;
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
public class JournalRepository {
  private final JdbcTemplate jdbc;

  public record Balance(
      UUID accountId,
      UUID organizationId,
      UUID providerAccountId,
      String currency,
      String kind,
      String amount,
      long postingCount,
      Instant lastPostedAt,
      Instant asOf) {}

  public UUID capture(UUID evidenceEvent) {
    DataScope.platform();
    return jdbc.queryForObject("SELECT ledger_post_capture(?)", UUID.class, evidenceEvent);
  }

  public UUID funding(UUID evidenceEvent, Money providerFee, Money platformFee) {
    DataScope.platform();
    if (providerFee == null
        || platformFee == null
        || !providerFee.currency().equals(platformFee.currency()))
      throw BusinessException.validationError("Funding fee currencies must match");
    return jdbc.queryForObject(
        "SELECT ledger_post_funding(?,?,?,?)",
        UUID.class,
        evidenceEvent,
        providerFee.currency(),
        providerFee.amount(),
        platformFee.amount());
  }

  public List<Balance> balances() {
    var scope = DataScope.platform();
    return jdbc.query(
        "SELECT * FROM ledger_account_balances WHERE platform_entity_id=? AND environment=? ORDER BY currency,account_kind,id",
        (r, n) ->
            new Balance(
                r.getObject("id", UUID.class),
                r.getObject("organization_id", UUID.class),
                r.getObject("provider_account_id", UUID.class),
                r.getString("currency"),
                r.getString("account_kind"),
                r.getBigDecimal("balance").toPlainString(),
                r.getLong("posting_count"),
                r.getTimestamp("last_posted_at") == null
                    ? null
                    : r.getTimestamp("last_posted_at").toInstant(),
                r.getTimestamp("as_of").toInstant()),
        scope.id(),
        scope.environment().name());
  }
}
