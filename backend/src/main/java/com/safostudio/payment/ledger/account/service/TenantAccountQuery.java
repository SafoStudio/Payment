package com.safostudio.payment.ledger.account.service;

import com.safostudio.payment.ledger.account.repository.AccountRepository;
import com.safostudio.payment.shared.cursor.ScopedCursorCodec;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.money.CurrencyPolicy;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import com.safostudio.payment.shared.security.TenantAuthorization;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class TenantAccountQuery {
  private final AccountRepository repository;
  private final ExecutionTransactions transactions;
  private final TenantAuthorization authorization;

  public record Account(UUID id, String currency, String kind) {}

  public record Balance(
      UUID id,
      String currency,
      String kind,
      String amount,
      String postingCount,
      String lastPostedAt,
      String asOf) {}

  public record Entry(
      String id,
      UUID journalId,
      String currency,
      String kind,
      String side,
      String amount,
      String effect,
      String reference,
      String createdAt) {}

  public record Statement(List<Entry> items, boolean hasMore, String nextCursor) {}

  public List<Balance> balanceView() {
    return balances().stream()
        .map(
            r ->
                new Balance(
                    r.id(),
                    r.currency(),
                    r.kind(),
                    r.amount(),
                    Long.toString(r.postingCount()),
                    r.lastPostedAt() == null ? null : r.lastPostedAt().toString(),
                    r.asOf().toString()))
        .toList();
  }

  public Statement statement(String currency, String after) {
    var context = ExecutionContexts.require();
    return transactions.read(
        context,
        () -> {
          authorization.require(context, Permissions.Organization.LEDGER_READ);
          CurrencyPolicy.scale(currency);
          AccountRepository.StatementCursor cursor = null;
          if (after != null) {
            int split = after.lastIndexOf('.');
            if (split < 1 || after.length() > 1100)
              throw BusinessException.validationError("Invalid statement cursor");
            try {
              int line = Integer.parseInt(after.substring(split + 1));
              if (line < 1 || line > 100) throw new IllegalArgumentException();
              cursor =
                  new AccountRepository.StatementCursor(
                      ScopedCursorCodec.decode("statement:" + currency, after.substring(0, split)),
                      line);
            } catch (IllegalArgumentException invalid) {
              throw BusinessException.validationError("Invalid statement cursor");
            }
          }
          var rows = repository.statement(currency, cursor);
          var shown = rows.stream().limit(50).toList();
          var items =
              shown.stream()
                  .map(
                      r ->
                          new Entry(
                              r.journalId() + ":" + r.lineNo(),
                              r.journalId(),
                              r.currency(),
                              r.kind(),
                              r.side(),
                              r.amount(),
                              r.effect(),
                              r.businessReference(),
                              r.createdAt().toString()))
                  .toList();
          boolean more = rows.size() > 50;
          var last = shown.isEmpty() ? null : shown.getLast();
          String next =
              more && last != null
                  ? ScopedCursorCodec.encode(
                          "statement:" + currency, last.createdAt(), last.journalId())
                      + "."
                      + last.lineNo()
                  : null;
          return new Statement(items, more, next);
        });
  }

  public List<AccountRepository.Balance> balances() {
    var context = ExecutionContexts.require();
    return transactions.read(
        context,
        () -> {
          authorization.require(context, Permissions.Organization.LEDGER_READ);
          return repository.merchantBalances();
        });
  }

  public List<Account> accounts() {
    var context = ExecutionContexts.require();
    return transactions.read(
        context,
        () -> {
          authorization.require(context, Permissions.Organization.LEDGER_READ);
          return repository.merchantAccounts().stream()
              .map(r -> new Account(r.id(), r.currency(), r.kind()))
              .toList();
        });
  }
}
