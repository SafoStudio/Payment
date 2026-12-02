package com.safostudio.payment.ledger.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.ledger.audit.service.AuditOutboxHandler;
import com.safostudio.payment.ledger.outbox.domain.OutboxEvent;
import com.safostudio.payment.ledger.outbox.handler.OutboxEventHandler;
import com.safostudio.payment.ledger.outbox.repository.OutboxEventRepository;
import com.safostudio.payment.ledger.outbox.service.OutboxPublisher;
import com.safostudio.payment.ledger.outbox.service.OutboxService;
import com.safostudio.payment.notification.outbox.NotificationOutboxHandler;
import com.safostudio.payment.shared.rls.RlsSystemContext;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
class TransactionalOutboxTests {

  @Autowired OutboxService outbox;
  @Autowired OutboxPublisher publisher;
  @Autowired OutboxEventRepository events;
  @Autowired AuditOutboxHandler audit;
  @Autowired NotificationOutboxHandler notifications;
  @Autowired PlatformTransactionManager transactions;
  @Autowired JdbcTemplate jdbc;

  @Test
  void appendingRequiresTheProducersTransaction() {
    assertThrows(
        IllegalTransactionStateException.class,
        () -> outbox.append("Payment", UUID.randomUUID(), "PaymentSucceeded", Map.of()));
  }

  @Test
  void producerRollbackDiscardsTheEvent() {
    UUID paymentId = UUID.randomUUID();
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              outbox.append("Payment", paymentId, "PaymentSucceeded", Map.of());
              status.setRollbackOnly();
            });
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE aggregate_id = ?", Integer.class, paymentId));
  }

  @Test
  @Transactional
  void replayKeepsOneAuditAndOneNotification() {
    try (RlsSystemContext ignored = RlsSystemContext.enter()) {
      UUID eventId = appendPayment("PaymentSucceeded");
      publisher.publish();
      assertDelivered(eventId);

      jdbc.update(
          "UPDATE outbox_events SET status = 'PENDING', processed_at = NULL WHERE event_id = ?",
          eventId);
      makeDue(eventId);
      publisher.publish();
      assertDelivered(eventId);
    }
  }

  @Test
  @Transactional
  void rollsBackHandlerWritesOnSqlFailureAndProcessesTheNextEvent() {
    try (RlsSystemContext ignored = RlsSystemContext.enter()) {
      UUID failing = appendPayment("PaymentFailed");
      UUID healthy = appendPayment("PaymentSucceeded");
      OutboxEventHandler brokenHandler =
          new OutboxEventHandler() {
            @Override
            public List<String> supportedEventTypes() {
              return List.of("PaymentFailed");
            }

            @Override
            public void handle(OutboxEvent event) {
              if (failing.equals(event.getEventId())) {
                jdbc.queryForObject("SELECT 1 / 0", Integer.class);
              }
            }
          };
      new OutboxPublisher(events, List.of(audit, notifications, brokenHandler), transactions)
          .publish();

      OutboxEvent failed = events.findByEventId(failing).orElseThrow();
      assertEquals(OutboxEvent.OutboxStatus.FAILED, failed.getStatus());
      assertEquals(1, failed.getAttempts());
      assertTrue(failed.getNextAttemptAt().isAfter(Instant.now()));
      assertEquals(0, auditCount(failing));
      assertEquals(0, notificationCount(failing));
      assertDelivered(healthy);

      makeDue(failing);
      publisher.publish();
      assertDelivered(failing);
    }
  }

  private UUID appendPayment(String eventType) {
    UUID paymentId = UUID.randomUUID();
    outbox.append(
        "Payment",
        paymentId,
        eventType,
        Map.of(
            "paymentId", paymentId.toString(),
            "amount", "10.00",
            "currency", "USD",
            "failureReason", "TEST"));
    UUID eventId =
        jdbc.queryForObject(
            "SELECT event_id FROM outbox_events WHERE aggregate_id = ?", UUID.class, paymentId);
    makeDue(eventId);
    return eventId;
  }

  private void makeDue(UUID eventId) {
    jdbc.update(
        """
        UPDATE outbox_events SET next_attempt_at = now() - interval '1 day'
        WHERE event_id = ?
        """,
        eventId);
  }

  private void assertDelivered(UUID eventId) {
    OutboxEvent processed = events.findByEventId(eventId).orElseThrow();
    assertEquals(OutboxEvent.OutboxStatus.PROCESSED, processed.getStatus());
    assertNotNull(processed.getProcessedAt());
    assertEquals(1, auditCount(eventId));
    assertEquals(1, notificationCount(eventId));
  }

  private int auditCount(UUID eventId) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM audit_log WHERE outbox_event_id = ?", Integer.class, eventId);
  }

  private int notificationCount(UUID eventId) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM notifications WHERE outbox_event_id = ?", Integer.class, eventId);
  }
}
