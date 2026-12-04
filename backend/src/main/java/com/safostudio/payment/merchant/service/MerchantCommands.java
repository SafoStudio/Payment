package com.safostudio.payment.merchant.service;

import com.safostudio.payment.merchant.repository.MerchantCommandRepository;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** API_KEY commands resolve routing and worker authority inside the trusted SQL boundary. */
@Service
@RequiredArgsConstructor
public class MerchantCommands {
  private final MerchantCommandRepository repository;
  private final ExecutionTransactions transactions;

  public UUID create(Money money, String method, String reference, String key, UUID binding) {
    money.positive();
    if (reference == null
        || reference.isBlank()
        || reference.length() > 200
        || method == null
        || !method.matches("[A-Z][A-Z0-9_]{0,39}"))
      throw new IllegalArgumentException("Invalid merchant payment fields");
    return transactions.write(
        ExecutionContexts.require(),
        () -> repository.create(money, method, reference, key, binding));
  }
}
