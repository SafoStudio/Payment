package com.safostudio.payment.ledger.transaction.dto;

import java.math.BigDecimal;
import java.util.UUID;
import lombok.Builder;
import lombok.Value;

@Value
@Builder
public class AdjustBalanceRequest {
  UUID walletId;
  BigDecimal amount;
  String reason;
  String idempotencyKey;
  String ipAddress;
  String userAgent;
}
