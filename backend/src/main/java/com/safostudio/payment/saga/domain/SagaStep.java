package com.safostudio.payment.saga.domain;

public enum SagaStep {
  INITIATE,
  AUTHORIZE,
  LEDGER,
  COMPENSATE
}
