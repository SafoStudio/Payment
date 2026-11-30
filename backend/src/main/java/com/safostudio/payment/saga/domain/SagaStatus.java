package com.safostudio.payment.saga.domain;

public enum SagaStatus {
  RUNNING,
  COMPLETED,
  FAILED,
  COMPENSATING,
  COMPENSATED,
  TIMED_OUT,
  CANCELLED
}
