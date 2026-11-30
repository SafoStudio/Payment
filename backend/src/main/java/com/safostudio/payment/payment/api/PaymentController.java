package com.safostudio.payment.payment.api;

import com.safostudio.payment.payment.api.input.CreatePaymentInput;
import com.safostudio.payment.payment.api.input.PaymentFilterInput;
import com.safostudio.payment.payment.domain.PaymentType;
import com.safostudio.payment.payment.service.PaymentService;
import com.safostudio.payment.payment.dto.CreatePaymentRequest;
import com.safostudio.payment.payment.dto.PaymentPageResponse;
import com.safostudio.payment.payment.dto.PaymentResponse;
import com.safostudio.payment.shared.config.SystemWalletsProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Controller
@RequiredArgsConstructor
public class PaymentController {

  private final PaymentService paymentService;
  private final SystemWalletsProperties systemWalletsProperties;

  @PreAuthorize("hasAuthority('payment:create')")
  @MutationMapping
  public PaymentResponse createPayment(@Argument CreatePaymentInput input) {
    CreatePaymentRequest request = CreatePaymentRequest.builder()
            .walletId(systemWalletsProperties.customerWalletId(input.currency()))
            .targetWalletId(input.targetWalletId())
            .amount(input.amount())
            .currency(input.currency())
            .method(input.method() == null ? null : input.method().name())
            .type(PaymentType.PAYMENT)
            .idempotencyKey(input.idempotencyKey())
            .description(input.description())
            .build();

    return paymentService.createPayment(request);
  }

  @PreAuthorize("hasAuthority('payment:cancel')")
  @MutationMapping
  public PaymentResponse processPayment(@Argument UUID id) {
    return paymentService.processPayment(id);
  }

  @PreAuthorize("hasAuthority('payment:cancel')")
  @MutationMapping
  public PaymentResponse cancelPayment(@Argument UUID id) {
    return paymentService.cancelPayment(id);
  }

  @PreAuthorize("hasAnyAuthority('payment:read:all', 'payment:read:own')")
  @QueryMapping
  public PaymentResponse payment(@Argument UUID id) {
    return paymentService.getPayment(id);
  }

  @PreAuthorize("hasAnyAuthority('payment:read:all', 'payment:read:own')")
  @QueryMapping
  public Optional<PaymentResponse> paymentByIdempotencyKey(@Argument String key) {
    return paymentService.getPaymentByIdempotencyKey(key);
  }

  @PreAuthorize("hasAnyAuthority('payment:read:all', 'payment:read:own')")
  @QueryMapping
  public List<PaymentResponse> paymentsByWallet(@Argument UUID walletId) {
    return paymentService.getPaymentsByWallet(walletId);
  }

  @PreAuthorize("hasAnyAuthority('payment:read:all', 'payment:read:own', 'payment:manage:own')")
  @QueryMapping
  public PaymentPageResponse payments(
          @Argument PaymentFilterInput filter,
          @Argument Integer limit,
          @Argument String after
  ) {
    String status = filter != null && filter.status() != null
            ? filter.status().name()
            : null;
    String type = filter != null && filter.type() != null
            ? filter.type().name()
            : null;
    String currency = filter != null ? filter.currency() : null;

    return paymentService.getPayments(status, type, currency, limit, after);
  }
}
