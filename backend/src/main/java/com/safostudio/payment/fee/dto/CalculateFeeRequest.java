package com.safostudio.payment.fee.dto;

import java.math.BigDecimal;
import java.util.UUID;
import lombok.Builder;
import lombok.Value;

@Value
@Builder
public class CalculateFeeRequest {
  String transactionType;
  BigDecimal amount;
  String currency;
  UUID fromWalletId;
  UUID toWalletId;
}
