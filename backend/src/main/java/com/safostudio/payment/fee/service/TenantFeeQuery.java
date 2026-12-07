package com.safostudio.payment.fee.service;

import com.safostudio.payment.fee.repository.FeeRepository;
import com.safostudio.payment.shared.exception.BusinessException;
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
public class TenantFeeQuery {
  private final FeeRepository repository;
  private final ExecutionTransactions transactions;
  private final TenantAuthorization authorization;

  public record Agreement(
      UUID id, String currency, String fixedAmount, String percentage, String version) {}

  public List<Agreement> agreements(String currency) {
    var context = ExecutionContexts.require();
    return transactions.read(
        context,
        () -> {
          authorization.require(context, Permissions.Organization.FEE_READ);
          if (currency == null || !currency.matches("[A-Z]{3}"))
            throw BusinessException.validationError("Invalid currency");
          return repository.agreements(currency).stream()
              .map(
                  r ->
                      new Agreement(
                          r.id(),
                          r.currency(),
                          r.fixedAmount().toPlainString(),
                          r.percentage().toPlainString(),
                          Long.toString(r.version())))
              .toList();
        });
  }
}
