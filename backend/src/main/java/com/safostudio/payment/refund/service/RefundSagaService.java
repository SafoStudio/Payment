package com.safostudio.payment.refund.service;

import com.safostudio.payment.payment.domain.Payment;
import com.safostudio.payment.payment.service.PaymentService;
import com.safostudio.payment.refund.domain.Refund;
import com.safostudio.payment.refund.domain.RefundStatus;
import com.safostudio.payment.refund.repository.RefundRepository;
import com.safostudio.payment.saga.domain.SagaInstance;
import com.safostudio.payment.saga.domain.SagaStatus;
import com.safostudio.payment.saga.domain.SagaStep;
import com.safostudio.payment.saga.service.SagaHandler;
import com.safostudio.payment.saga.service.SagaQueue;
import com.safostudio.payment.shared.exception.BusinessException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class RefundSagaService implements SagaHandler {

  public static final String SAGA_TYPE = "REFUND_ASYNC";
  private static final String AGGREGATE_TYPE = "REFUND";
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final SagaQueue sagaQueue;
  private final RefundRepository refundRepository;
  private final PaymentService payments;
  private final RefundProcessor processor;

  @Override
  public String sagaType() {
    return SAGA_TYPE;
  }

  public void start(Refund refund) {
    sagaQueue.start(SAGA_TYPE, AGGREGATE_TYPE, refund.getId(), snapshot(refund), false);
  }

  public Refund requestProcessing(UUID refundId) {
    Refund refund = getRefund(refundId);
    if (refund.getStatus() == RefundStatus.PENDING) {
      sagaQueue.enqueue(SAGA_TYPE, AGGREGATE_TYPE, refundId);
    }
    return refund;
  }

  @Override
  public void execute(SagaInstance saga) {
    Refund refund = getRefund(saga.getAggregateId());
    Payment payment = payments.lockForRefund(refund.getPaymentId());
    switch (saga.getCurrentStep()) {
      case INITIATE -> {
        // The parent lock serializes reservations across refunds for the same payment.
        if (refundRepository.existsByPaymentIdAndStatus(payment.getId(), RefundStatus.PROCESSING)) {
          saga.defer(Duration.ofSeconds(1));
        } else {
          advance(saga, processor.selectProvider(refund, payment), SagaStep.AUTHORIZE);
        }
      }
      case AUTHORIZE -> advance(saga, processor.authorize(refund, payment), SagaStep.LEDGER);
      case LEDGER ->
          saga.finish(
              SagaStatus.COMPLETED, null, snapshot(processor.postTransfer(refund, payment)));
      default ->
          throw BusinessException.internalError(
              "Invalid refund saga step: " + saga.getCurrentStep());
    }
  }

  private void advance(SagaInstance saga, Refund refund, SagaStep nextStep) {
    if (refund.isFailed()) {
      saga.finish(SagaStatus.FAILED, refund.getFailureReason(), snapshot(refund));
    } else {
      saga.advanceTo(nextStep, snapshot(refund));
    }
  }

  @Override
  public void finish(SagaInstance saga, SagaStatus status, String reason) {
    var existing = refundRepository.findById(saga.getAggregateId());
    if (existing.isEmpty()) {
      saga.finish(status, "REFUND_NOT_FOUND", saga.getPayload());
      return;
    }
    Refund refund = existing.get();
    Payment payment = payments.lockForRefund(refund.getPaymentId());
    String failureReason = saga.getCurrentStep() == SagaStep.LEDGER ? "LEDGER_FAILED" : reason;
    if (refund.getStatus() == RefundStatus.PENDING
        || refund.getStatus() == RefundStatus.PROCESSING) {
      refund = processor.fail(refund, payment, refund.getProviderId(), failureReason);
    }
    saga.finish(status, failureReason, snapshot(refund));
  }

  private Refund getRefund(UUID refundId) {
    return refundRepository
        .findById(refundId)
        .orElseThrow(() -> BusinessException.refundNotFound(refundId));
  }

  private String snapshot(Refund refund) {
    Map<String, Object> payload = new HashMap<>();
    payload.put("refundId", refund.getId().toString());
    payload.put("paymentId", refund.getPaymentId().toString());
    payload.put("amount", refund.getAmount().toPlainString());
    payload.put("currency", refund.getCurrency());
    payload.put("status", refund.getStatus().name());
    payload.put("providerId", refund.getProviderId());
    payload.put("providerReference", refund.getProviderReference());
    return MAPPER.writeValueAsString(payload);
  }
}
