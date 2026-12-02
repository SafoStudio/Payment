package com.safostudio.payment.saga;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.safostudio.payment.payment.domain.PaymentStatus;
import com.safostudio.payment.payment.domain.PaymentType;
import com.safostudio.payment.payment.dto.CreatePaymentRequest;
import com.safostudio.payment.payment.service.PaymentService;
import com.safostudio.payment.provider.service.ProviderService;
import com.safostudio.payment.refund.domain.RefundStatus;
import com.safostudio.payment.refund.dto.CreateRefundRequest;
import com.safostudio.payment.refund.service.RefundService;
import com.safostudio.payment.saga.service.SagaWorker;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.exception.ErrorCode;
import com.safostudio.payment.shared.rls.RlsSystemContext;
import com.safostudio.payment.wallet.domain.Wallet;
import com.safostudio.payment.wallet.domain.WalletStatus;
import com.safostudio.payment.wallet.repository.WalletRepository;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = "payment.saga.batch-size=1")
@Transactional
class AsyncSagaTests {

  @Autowired PaymentService payments;
  @Autowired RefundService refunds;
  @Autowired SagaWorker worker;
  @Autowired WalletRepository wallets;
  @Autowired JdbcTemplate jdbc;
  @Autowired ProviderService providers;
  @Autowired PlatformTransactionManager transactions;

  @Test
  void paymentAndApprovedRefundProgressThroughSeparateSteps() {
    try (RlsSystemContext ignored = RlsSystemContext.enter()) {
      var request = paymentRequest(wallet("100"), wallet("100"));
      var created = payments.createPayment(request);
      assertEquals(PaymentStatus.PENDING, created.getStatus());
      assertEquals(created.getId(), payments.createPayment(request).getId());

      runStep(created.getId());
      var routed = payments.getPayment(created.getId());
      assertEquals(PaymentStatus.PROCESSING, routed.getStatus());
      assertNotNull(routed.getProviderId());
      assertNull(routed.getProviderReference());

      runStep(created.getId());
      var approved = payments.getPayment(created.getId());
      assertEquals(PaymentStatus.PROCESSING, approved.getStatus());
      assertNotNull(approved.getProviderReference());
      assertNull(approved.getTransactionId());

      runStep(created.getId());
      var paid = payments.getPayment(created.getId());
      assertEquals(PaymentStatus.SUCCEEDED, paid.getStatus());
      assertNotNull(paid.getTransactionId());
      assertEquals(1, countEvents(paid.getId(), "PaymentSucceeded"));
      assertProviderInUse(paid.getProviderId());

      var refundRequest =
          CreateRefundRequest.builder()
              .paymentId(paid.getId())
              .amount(new BigDecimal("10.00"))
              .currency("USD")
              .idempotencyKey(UUID.randomUUID().toString())
              .build();
      var refund = refunds.createRefund(refundRequest);
      assertEquals(RefundStatus.PENDING, refund.getStatus());
      assertNull(
          jdbc.queryForObject(
              "SELECT next_attempt_at FROM saga_instances WHERE aggregate_id = ?",
              java.sql.Timestamp.class,
              refund.getId()));

      assertEquals(RefundStatus.PENDING, refunds.processRefund(refund.getId()).getStatus());
      assertEquals(RefundStatus.PENDING, refunds.processRefund(refund.getId()).getStatus());
      runStep(refund.getId());
      runStep(refund.getId());
      assertNull(refunds.getRefund(refund.getId()).getRefundTransactionId());
      runStep(refund.getId());
      var completed = refunds.getRefund(refund.getId());
      assertEquals(RefundStatus.COMPLETED, completed.getStatus());
      assertNotNull(completed.getRefundTransactionId());
      assertEquals(refund.getId(), refunds.createRefund(refundRequest).getId());
      assertEquals(1, countEvents(refund.getId(), "RefundCompleted"));
    }
  }

  @Test
  void ledgerFailureRetainsApprovalAndRollsBackTransfer() {
    try (RlsSystemContext ignored = RlsSystemContext.enter()) {
      UUID source = wallet("0");
      UUID target = wallet("100");
      var payment = payments.createPayment(paymentRequest(source, target));
      runStep(payment.getId());
      runStep(payment.getId());
      runStep(payment.getId());

      var failed = payments.getPayment(payment.getId());
      assertEquals(PaymentStatus.FAILED, failed.getStatus());
      assertEquals("LEDGER_FAILED", failed.getFailureReason());
      assertNotNull(failed.getProviderReference());
      assertNull(failed.getTransactionId());
      assertEquals(
          0,
          jdbc.queryForObject(
              "SELECT count(*) FROM transactions WHERE reference_id = ?",
              Integer.class,
              payment.getId()));
      assertEquals(1, countEvents(payment.getId(), "PaymentFailed"));
    }
  }

  @Test
  void cancellationPreventsProviderRoutingAndLedgerPosting() {
    try (RlsSystemContext ignored = RlsSystemContext.enter()) {
      var payment = payments.createPayment(paymentRequest(wallet("100"), wallet("100")));
      payments.cancelPayment(payment.getId());
      runStep(payment.getId());

      var cancelled = payments.getPayment(payment.getId());
      assertEquals(PaymentStatus.CANCELLED, cancelled.getStatus());
      assertNull(cancelled.getProviderId());
      assertNull(cancelled.getTransactionId());
      assertEquals(
          "CANCELLED",
          jdbc.queryForObject(
              "SELECT status FROM saga_instances WHERE aggregate_id = ?",
              String.class,
              payment.getId()));
    }
  }

  private CreatePaymentRequest paymentRequest(UUID source, UUID target) {
    return CreatePaymentRequest.builder()
        .walletId(source)
        .targetWalletId(target)
        .amount(new BigDecimal("20.00"))
        .currency("USD")
        .method("CARD")
        .type(PaymentType.PAYMENT)
        .idempotencyKey(UUID.randomUUID().toString())
        .build();
  }

  private UUID wallet(String amount) {
    return wallets
        .save(
            Wallet.builder()
                .status(WalletStatus.ACTIVE)
                .currency("USD")
                .balance(new BigDecimal(amount))
                .createdAt(java.time.Instant.now())
                .updatedAt(java.time.Instant.now())
                .build())
        .getId();
  }

  private void runStep(UUID aggregateId) {
    // The test transaction shares one PostgreSQL now() with all worker calls.
    jdbc.update(
        """
        UPDATE saga_instances SET next_attempt_at = now() - interval '1 day'
        WHERE aggregate_id = ? AND next_attempt_at IS NOT NULL
        """,
        aggregateId);
    worker.poll();
  }

  private int countEvents(UUID aggregateId, String eventType) {
    return jdbc.queryForObject(
        """
        SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = ?
        """,
        Integer.class,
        aggregateId,
        eventType);
  }

  private void assertProviderInUse(UUID providerId) {
    // The FK violation aborts its SQL transaction. Isolate it from the rest of the fixture.
    var savepoint = new TransactionTemplate(transactions);
    savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    BusinessException failure =
        assertThrows(
            BusinessException.class,
            () -> savepoint.executeWithoutResult(status -> providers.delete(providerId)));
    assertEquals(ErrorCode.PROVIDER_IN_USE, failure.getCode());
  }
}
