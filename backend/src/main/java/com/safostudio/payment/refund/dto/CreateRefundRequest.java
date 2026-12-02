package com.safostudio.payment.refund.dto;

import java.math.BigDecimal;
import java.util.UUID;
import lombok.Builder;
import lombok.Value;

@Value
@Builder
public class CreateRefundRequest {
  UUID paymentId;
  BigDecimal amount;
  String currency;
  String reason;
  String idempotencyKey;
}
