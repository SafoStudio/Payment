package com.safostudio.payment.saga.service;

import com.safostudio.payment.saga.domain.SagaInstance;
import com.safostudio.payment.saga.domain.SagaStatus;

public interface SagaHandler {

  String sagaType();

  void execute(SagaInstance saga);

  void finish(SagaInstance saga, SagaStatus status, String reason);
}
