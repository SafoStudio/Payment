package com.safostudio.payment.fee.repository;

import com.safostudio.payment.fee.domain.Fee;
import java.util.List;
import java.util.UUID;
import org.springframework.data.repository.CrudRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface FeeRepository extends CrudRepository<Fee, UUID> {
  List<Fee> findByTransactionId(UUID transactionId);

  List<Fee> findByFromWalletId(UUID walletId);
}
