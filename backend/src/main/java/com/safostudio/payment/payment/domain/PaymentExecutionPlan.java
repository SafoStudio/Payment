package com.safostudio.payment.payment.domain;

import com.safostudio.payment.shared.money.Money;
import java.util.UUID;

/** Trusted, stored dispatch snapshot, with no credentials or arbitrary provider payload. */
public record PaymentExecutionPlan(
    Action action,
    UUID operationId,
    UUID paymentId,
    UUID attemptId,
    UUID providerOperationId,
    UUID accountId,
    String adapter,
    long attemptVersion,
    String reference,
    Money amount,
    String method,
    int httpTimeoutMs) {
  public enum Action {
    SUBMIT,
    QUERY,
    WAIT,
    ACCOUNTING,
    ACK
  }

  @Override
  public String toString() {
    return "PaymentExecutionPlan[action="
        + action
        + ", attemptId="
        + attemptId
        + ", details=REDACTED]";
  }
}
