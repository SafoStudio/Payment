package com.safostudio.payment.saga.service;

import com.safostudio.payment.saga.domain.SagaInstance;
import com.safostudio.payment.saga.repository.SagaRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class SagaQueue {

  private final SagaRepository repository;

  @Value("${payment.saga.timeout:PT2M}")
  private Duration timeout;

  public void start(
      String sagaType, String aggregateType, UUID aggregateId, String payload, boolean dispatch) {
    SagaInstance saga = SagaInstance.create(sagaType, aggregateType, aggregateId, payload);
    if (dispatch) {
      saga.enqueue(timeout);
    }
    repository.save(saga);
  }

  public void enqueue(String sagaType, String aggregateType, UUID aggregateId) {
    repository.enqueue(sagaType, aggregateType, aggregateId, Instant.now().plus(timeout));
  }
}
