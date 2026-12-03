package com.safostudio.payment.ledger.account.service;

import com.safostudio.payment.ledger.account.repository.AccountRepository;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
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

  public List<AccountRepository.Balance> balances() {
    var context = ExecutionContexts.require();
    return transactions.read(
        context,
        () -> {
          authorization.require(context, "org:ledger:read");
          return repository.merchantBalances();
        });
  }

  public List<Account> accounts() {
    var context = ExecutionContexts.require();
    return transactions.read(
        context,
        () -> {
          authorization.require(context, "org:ledger:read");
          return repository.merchantAccounts().stream()
              .map(r -> new Account(r.id(), r.currency(), r.kind()))
              .toList();
        });
  }
}
