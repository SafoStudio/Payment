package com.safostudio.payment.refund.service;

import com.safostudio.payment.ledger.outbox.service.OutboxService;
import com.safostudio.payment.ledger.transaction.domain.TransactionReference;
import com.safostudio.payment.ledger.transaction.dto.TransferRequest;
import com.safostudio.payment.ledger.transaction.service.TransferService;
import com.safostudio.payment.payment.domain.Payment;
import com.safostudio.payment.payment.service.PaymentService;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.domain.Provider;
import com.safostudio.payment.provider.service.ProviderOperations;
import com.safostudio.payment.provider.service.ProviderQueryService;
import com.safostudio.payment.refund.domain.Refund;
import com.safostudio.payment.refund.repository.RefundRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class RefundProcessor {

  private static final String NO_PROVIDER = "NO_PROVIDER_AVAILABLE";

  private final RefundRepository refundRepository;
  private final PaymentService payments;
  private final TransferService transferService;
  private final ProviderQueryService providers;
  private final ProviderOperations providerOperations;
  private final OutboxService outboxService;

  public Refund selectProvider(Refund refund, Payment payment) {
    if (!payment.isSucceeded()) {
      throw BusinessException.paymentCannotRefund(payment.getStatus());
    }

    refund.process();
    if (refund.getAmount().compareTo(payment.getAmount()) > 0) {
      throw BusinessException.refundExceedsPayment(refund.getAmount(), payment.getAmount());
    }
    if (!payment.getCurrency().equals(refund.getCurrency())) {
      throw BusinessException.currencyMismatch(payment.getCurrency(), refund.getCurrency());
    }

    if (payment.getProviderId() == null) {
      return fail(refund, payment, null, NO_PROVIDER);
    }

    Provider provider = providers.findById(payment.getProviderId()).orElse(null);
    if (provider == null || !provider.isActive()) {
      return fail(refund, payment, payment.getProviderId(), NO_PROVIDER);
    }

    refund.setProviderId(provider.getId());
    return refundRepository.save(refund);
  }

  public Refund authorize(Refund refund, Payment payment) {
    Provider provider = providers.findById(refund.getProviderId()).orElse(null);
    if (provider == null || !provider.isActive()) {
      return fail(refund, payment, refund.getProviderId(), NO_PROVIDER);
    }

    ProviderResult result =
        providerOperations.refund(
            provider,
            payment.getId(),
            refund.getId(),
            payment.getProviderReference(),
            refund.getAmount(),
            refund.getCurrency(),
            payment.getMethod());

    if (!result.isApproved()) {
      String reason = result.declineCode() != null ? result.declineCode() : "PROVIDER_ERROR";
      log.info(
          "Refund {} not approved by provider {}: status={}, reason={}",
          refund.getId(),
          provider.getCode(),
          result.status(),
          reason);
      return fail(refund, payment, provider.getId(), reason);
    }

    refund.setProviderReference(result.providerReference());
    return refundRepository.save(refund);
  }

  public Refund postTransfer(Refund refund, Payment payment) {
    TransferRequest transferRequest =
        TransferRequest.builder()
            .fromWalletId(payment.getTargetWalletId())
            .toWalletId(payment.getWalletId())
            .amount(refund.getAmount())
            .currency(refund.getCurrency())
            .idempotencyKey("refund-" + refund.getId())
            .description("Refund for payment: " + payment.getId())
            .build();

    var transaction =
        transferService.transfer(transferRequest, TransactionReference.refund(refund.getId()));

    refund.complete(transaction.getId(), refund.getProviderId(), refund.getProviderReference());

    payments.markRefunded(payment);

    Refund saved = refundRepository.save(refund);

    Map<String, Object> payload = new HashMap<>();
    payload.put("refundId", saved.getId().toString());
    payload.put("paymentId", saved.getPaymentId().toString());
    payload.put("amount", saved.getAmount().toPlainString());
    payload.put("currency", saved.getCurrency());
    payload.put("targetWalletId", payment.getTargetWalletId().toString());
    payload.put("providerId", saved.getProviderId().toString());
    payload.put("providerReference", saved.getProviderReference());
    payload.put("failureReason", null);
    payload.put("refundTransactionId", transaction.getId().toString());

    outboxService.append("Refund", saved.getId(), "RefundCompleted", payload);
    return saved;
  }

  public Refund fail(Refund refund, Payment payment, UUID providerId, String failureReason) {
    refund.fail(providerId, failureReason);
    Refund saved = refundRepository.save(refund);

    Map<String, Object> payload = new HashMap<>();
    payload.put("refundId", saved.getId().toString());
    payload.put("paymentId", saved.getPaymentId().toString());
    payload.put("amount", saved.getAmount().toPlainString());
    payload.put("currency", saved.getCurrency());
    payload.put("targetWalletId", payment.getTargetWalletId().toString());
    payload.put("providerId", providerId != null ? providerId.toString() : null);
    payload.put("providerReference", saved.getProviderReference());
    payload.put("failureReason", failureReason);
    payload.put("refundTransactionId", null);

    outboxService.append("Refund", saved.getId(), "RefundFailed", payload);
    return saved;
  }
}
