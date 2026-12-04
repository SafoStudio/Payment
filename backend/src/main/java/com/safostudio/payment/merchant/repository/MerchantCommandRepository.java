package com.safostudio.payment.merchant.repository;

import com.safostudio.payment.shared.money.Money;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class MerchantCommandRepository {
  private final JdbcTemplate jdbc;

  public UUID create(Money money, String method, String reference, String key, UUID binding) {
    return jdbc.queryForObject(
        "SELECT merchant_payment_create(?,?,?,?,?,?)",
        UUID.class,
        money.amount(),
        money.currency(),
        method,
        reference,
        key,
        binding);
  }
}
