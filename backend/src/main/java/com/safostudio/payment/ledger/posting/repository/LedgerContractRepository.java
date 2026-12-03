package com.safostudio.payment.ledger.posting.repository;

import com.safostudio.payment.shared.security.DataScope;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class LedgerContractRepository {
  private final JdbcTemplate jdbc;

  public record Approval(
      UUID id,
      String operation,
      String state,
      String payload,
      String payloadHash,
      Instant expiresAt) {}

  public record Reservation(
      UUID id, String kind, String state, String currency, String amount, UUID providerAccountId) {}

  public UUID prepare(UUID evidence) {
    DataScope.platform();
    return jdbc.queryForObject("SELECT ledger_prepare_approval(?)", UUID.class, evidence);
  }

  public UUID approve(UUID approval, String hash) {
    DataScope.platform();
    return jdbc.queryForObject("SELECT ledger_approve(?,?)", UUID.class, approval, hash);
  }

  public UUID reserve(UUID approval) {
    DataScope.platform();
    return jdbc.queryForObject("SELECT ledger_reserve(?)", UUID.class, approval);
  }

  public UUID settle(UUID evidence) {
    DataScope.platform();
    return jdbc.queryForObject("SELECT ledger_settle_reservation(?)", UUID.class, evidence);
  }

  public UUID reverse(UUID approval) {
    DataScope.platform();
    return jdbc.queryForObject("SELECT ledger_reverse(?)", UUID.class, approval);
  }

  public Approval approval(UUID id) {
    var scope = DataScope.platform();
    return jdbc.queryForObject(
        "SELECT id,operation,state,payload::text,payload_hash,expires_at FROM ledger_approvals WHERE id=? AND platform_entity_id=? AND environment=?",
        (r, n) ->
            new Approval(
                r.getObject(1, UUID.class),
                r.getString(2),
                r.getString(3),
                r.getString(4),
                r.getString(5),
                r.getTimestamp(6).toInstant()),
        id,
        scope.id(),
        scope.environment().name());
  }

  public Reservation reservation(UUID id) {
    var scope = DataScope.platform();
    return jdbc.queryForObject(
        "SELECT id,kind,state,currency,amount,provider_account_id FROM ledger_reservations WHERE id=? AND platform_entity_id=? AND environment=?",
        (r, n) ->
            new Reservation(
                r.getObject(1, UUID.class),
                r.getString(2),
                r.getString(3),
                r.getString(4),
                r.getBigDecimal(5).toPlainString(),
                r.getObject(6, UUID.class)),
        id,
        scope.id(),
        scope.environment().name());
  }
}
