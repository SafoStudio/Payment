package com.safostudio.payment.ledger.account.repository;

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
public class AccountRepository {
  private final JdbcTemplate jdbc;

  public record MerchantAccount(UUID id, String currency, String kind) {}

  public record Book(UUID id, String currency) {}

  public record Balance(
      UUID id,
      String currency,
      String kind,
      String amount,
      long postingCount,
      Instant lastPostedAt,
      Instant asOf) {}

  public List<Balance> merchantBalances() {
    var s = DataScope.tenant();
    return jdbc.query(
        "SELECT * FROM merchant_account_balances WHERE organization_id=? AND environment=? ORDER BY currency,account_kind,id",
        (r, n) ->
            new Balance(
                r.getObject("id", UUID.class),
                r.getString("currency"),
                r.getString("account_kind"),
                r.getBigDecimal("balance").toPlainString(),
                r.getLong("posting_count"),
                r.getTimestamp("last_posted_at") == null
                    ? null
                    : r.getTimestamp("last_posted_at").toInstant(),
                r.getTimestamp("as_of").toInstant()),
        s.id(),
        s.environment().name());
  }

  public List<MerchantAccount> merchantAccounts() {
    var s = DataScope.tenant();
    return jdbc.query(
        "SELECT id,currency,account_kind FROM merchant_accounts WHERE organization_id=? AND environment=? ORDER BY currency,account_kind,id",
        (r, n) -> new MerchantAccount(r.getObject(1, UUID.class), r.getString(2), r.getString(3)),
        s.id(),
        s.environment().name());
  }

  public List<Book> books() {
    var s = DataScope.platform();
    return jdbc.query(
        "SELECT id,currency FROM books WHERE platform_entity_id=? AND environment=? ORDER BY currency,id",
        (r, n) -> new Book(r.getObject(1, UUID.class), r.getString(2)),
        s.id(),
        s.environment().name());
  }
}
