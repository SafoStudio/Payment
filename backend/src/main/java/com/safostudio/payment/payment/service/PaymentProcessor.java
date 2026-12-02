package com.safostudio.payment.payment.service;

import com.safostudio.payment.ledger.outbox.service.OutboxService;
import com.safostudio.payment.ledger.transaction.domain.TransactionReference;
import com.safostudio.payment.ledger.transaction.dto.TransferRequest;
import com.safostudio.payment.ledger.transaction.service.TransferService;
import com.safostudio.payment.payment.domain.Payment;
import com.safostudio.payment.payment.repository.PaymentRepository;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.domain.Provider;
import com.safostudio.payment.provider.service.ProviderOperations;
import com.safostudio.payment.provider.service.ProviderQueryService;
import com.safostudio.payment.routing.dto.ResolvedProvider;
import com.safostudio.payment.routing.service.ProviderRoutingService;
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
public class PaymentProcessor {

  private static final String NO_PROVIDER = "NO_PROVIDER_AVAILABLE";

  private final TransferService transferService;
  private final PaymentRepository paymentRepository;
  private final ProviderRoutingService providerRoutingService;
  private final ProviderOperations providerOperations;
  private final ProviderQueryService providers;
  private final OutboxService outboxService;

  public Payment selectProvider(Payment payment) {
    payment.markAsProcessing();
    ResolvedProvider resolved;
    try {
      resolved =
          providerRoutingService.resolve(
              payment.getMethod(), payment.getCurrency(), payment.getAmount());
    } catch (BusinessException e) {
      log.warn("No provider for payment {}: {}", payment.getId(), e.getMessage());
      return fail(payment, null, NO_PROVIDER);
    }

    Provider provider = providers.findById(resolved.providerId()).orElse(null);
    if (provider == null || !provider.isActive()) {
      return fail(payment, null, NO_PROVIDER);
    }

    payment.setProviderId(provider.getId());
    return paymentRepository.save(payment);
  }

  public Payment authorize(Payment payment) {
    Provider provider = providers.findById(payment.getProviderId()).orElse(null);
    if (provider == null || !provider.isActive()) {
      return fail(payment, payment.getProviderId(), NO_PROVIDER);
    }

    ProviderResult result =
        providerOperations.authorize(
            provider,
            payment.getId(),
            payment.getAmount(),
            payment.getCurrency(),
            payment.getMethod());

    if (!result.isApproved()) {
      String reason = result.declineCode() != null ? result.declineCode() : "PROVIDER_ERROR";
      log.info(
          "Payment {} not approved by provider {}: status={}, reason={}",
          payment.getId(),
          provider.getCode(),
          result.status(),
          reason);
      return fail(payment, provider.getId(), reason);
    }

    payment.setProviderReference(result.providerReference());
    return paymentRepository.save(payment);
  }

  public Payment fail(Payment payment, UUID providerId, String failureReason) {
    payment.fail(providerId, failureReason);
    Payment saved = paymentRepository.save(payment);

    Map<String, Object> payload = new HashMap<>();
    payload.put("paymentId", saved.getId().toString());
    payload.put("amount", saved.getAmount().toPlainString());
    payload.put("currency", saved.getCurrency());
    payload.put("method", saved.getMethod());
    payload.put("targetWalletId", saved.getTargetWalletId().toString());
    payload.put("providerId", providerId != null ? providerId.toString() : null);
    payload.put("providerReference", saved.getProviderReference());
    payload.put("failureReason", failureReason);
    payload.put("transactionId", null);

    outboxService.append("Payment", saved.getId(), "PaymentFailed", payload);
    return saved;
  }

  public Payment postTransfer(Payment payment) {
    TransferRequest request =
        TransferRequest.builder()
            .fromWalletId(payment.getWalletId())
            .toWalletId(payment.getTargetWalletId())
            .amount(payment.getAmount())
            .currency(payment.getCurrency())
            .idempotencyKey(payment.getIdempotencyKey())
            .description(payment.getDescription())
            .build();

    var transaction =
        transferService.transfer(request, TransactionReference.payment(payment.getId()));
    payment.succeed(transaction.getId(), payment.getProviderId(), payment.getProviderReference());
    Payment saved = paymentRepository.save(payment);

    Map<String, Object> payload = new HashMap<>();
    payload.put("paymentId", saved.getId().toString());
    payload.put("amount", saved.getAmount().toPlainString());
    payload.put("currency", saved.getCurrency());
    payload.put("method", saved.getMethod());
    payload.put("targetWalletId", saved.getTargetWalletId().toString());
    payload.put("providerId", saved.getProviderId().toString());
    payload.put("providerReference", saved.getProviderReference());
    payload.put("failureReason", null);
    payload.put("transactionId", transaction.getId().toString());

    outboxService.append("Payment", saved.getId(), "PaymentSucceeded", payload);
    return saved;
  }
}
