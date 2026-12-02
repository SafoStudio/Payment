package com.safostudio.payment.payment.service;

import com.safostudio.payment.payment.domain.Payment;
import com.safostudio.payment.payment.domain.PaymentStatus;
import com.safostudio.payment.payment.repository.PaymentRepository;
import com.safostudio.payment.saga.domain.SagaInstance;
import com.safostudio.payment.saga.domain.SagaStatus;
import com.safostudio.payment.saga.domain.SagaStep;
import com.safostudio.payment.saga.service.SagaHandler;
import com.safostudio.payment.saga.service.SagaQueue;
import com.safostudio.payment.shared.exception.BusinessException;
import java.util.HashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class PaymentSagaService implements SagaHandler {

  public static final String SAGA_TYPE = "PAYMENT_ASYNC";
  private static final String AGGREGATE_TYPE = "PAYMENT";
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final SagaQueue sagaQueue;
  private final PaymentRepository paymentRepository;
  private final PaymentProcessor processor;

  @Override
  public String sagaType() {
    return SAGA_TYPE;
  }

  public void start(Payment payment) {
    sagaQueue.start(SAGA_TYPE, AGGREGATE_TYPE, payment.getId(), snapshot(payment), true);
  }

  @Override
  public void execute(SagaInstance saga) {
    Payment payment = lockPayment(saga);
    if (payment.getStatus() == PaymentStatus.CANCELLED) {
      saga.finish(SagaStatus.CANCELLED, null, snapshot(payment));
      return;
    }
    switch (saga.getCurrentStep()) {
      case INITIATE -> advance(saga, processor.selectProvider(payment), SagaStep.AUTHORIZE);
      case AUTHORIZE -> advance(saga, processor.authorize(payment), SagaStep.LEDGER);
      case LEDGER ->
          saga.finish(SagaStatus.COMPLETED, null, snapshot(processor.postTransfer(payment)));
      default ->
          throw BusinessException.internalError(
              "Invalid payment saga step: " + saga.getCurrentStep());
    }
  }

  private void advance(SagaInstance saga, Payment payment, SagaStep nextStep) {
    if (payment.isFailed()) {
      saga.finish(SagaStatus.FAILED, payment.getFailureReason(), snapshot(payment));
    } else {
      saga.advanceTo(nextStep, snapshot(payment));
    }
  }

  @Override
  public void finish(SagaInstance saga, SagaStatus status, String reason) {
    var existing = paymentRepository.findByIdForUpdate(saga.getAggregateId());
    if (existing.isEmpty()) {
      saga.finish(status, "PAYMENT_NOT_FOUND", saga.getPayload());
      return;
    }
    Payment payment = existing.get();
    String failureReason = saga.getCurrentStep() == SagaStep.LEDGER ? "LEDGER_FAILED" : reason;
    if (payment.isPending() || payment.getStatus() == PaymentStatus.PROCESSING) {
      payment = processor.fail(payment, payment.getProviderId(), failureReason);
    }
    if (payment.getStatus() == PaymentStatus.CANCELLED) {
      saga.finish(SagaStatus.CANCELLED, null, snapshot(payment));
    } else {
      saga.finish(status, failureReason, snapshot(payment));
    }
  }

  private Payment lockPayment(SagaInstance saga) {
    return paymentRepository
        .findByIdForUpdate(saga.getAggregateId())
        .orElseThrow(() -> BusinessException.paymentNotFound(saga.getAggregateId()));
  }

  private String snapshot(Payment payment) {
    Map<String, Object> payload = new HashMap<>();
    payload.put("paymentId", payment.getId().toString());
    payload.put("amount", payment.getAmount().toPlainString());
    payload.put("currency", payment.getCurrency());
    payload.put("status", payment.getStatus().name());
    payload.put("providerId", payment.getProviderId());
    payload.put("providerReference", payment.getProviderReference());
    return MAPPER.writeValueAsString(payload);
  }
}
