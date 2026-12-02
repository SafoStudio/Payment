package com.safostudio.payment.ledger.audit.service;

import com.safostudio.payment.ledger.audit.repository.AuditLogRepository;
import com.safostudio.payment.ledger.outbox.domain.OutboxEvent;
import com.safostudio.payment.ledger.outbox.handler.OutboxEventHandler;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class AuditOutboxHandler implements OutboxEventHandler {

  private final AuditLogRepository auditLogRepository;

  @Override
  public List<String> supportedEventTypes() {
    return List.of("PaymentSucceeded", "PaymentFailed", "RefundCompleted", "RefundFailed");
  }

  @Override
  public void handle(OutboxEvent event) {
    auditLogRepository.insertOutboxEntry(
        event.getAggregateType(),
        event.getAggregateId(),
        event.getEventType(),
        event.getPayload(),
        event.getEventId());
  }
}
