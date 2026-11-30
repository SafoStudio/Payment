package com.safostudio.payment.ledger.outbox.service;

import com.safostudio.payment.ledger.outbox.domain.OutboxEvent;
import com.safostudio.payment.ledger.outbox.handler.OutboxEventHandler;
import com.safostudio.payment.ledger.outbox.repository.OutboxEventRepository;
import com.safostudio.payment.shared.rls.RlsSystemContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Component
public class OutboxPublisher {

  private static final int BATCH_SIZE = 50;
  private static final int MAX_ATTEMPTS = 5;
  private static final Duration BASE_BACKOFF = Duration.ofSeconds(5);

  private final OutboxEventRepository outboxEventRepository;
  private final Map<String, List<OutboxEventHandler>> handlersByEventType;
  private final TransactionTemplate transaction;
  private final TransactionTemplate delivery;

  public OutboxPublisher(OutboxEventRepository outboxEventRepository, List<OutboxEventHandler> handlers,
                         PlatformTransactionManager transactionManager) {
    this.outboxEventRepository = outboxEventRepository;
    this.handlersByEventType = handlers.stream()
            .flatMap(handler -> handler.supportedEventTypes().stream().distinct()
                    .map(type -> Map.entry(type, handler)))
            .collect(Collectors.groupingBy(Map.Entry::getKey,
                    Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
    this.transaction = new TransactionTemplate(transactionManager);
    this.delivery = new TransactionTemplate(transactionManager);
    // Roll back handler writes on failure while retaining the claimed row lock.
    this.delivery.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
  }

  @Scheduled(fixedDelayString = "${payment.outbox.poll-interval:PT2S}")
  public void publish() {
    try (RlsSystemContext ignored = RlsSystemContext.enter()) {
      for (int i = 0; i < BATCH_SIZE; i++) {
        if (!Boolean.TRUE.equals(transaction.execute(status -> dispatchNext()))) {
          break;
        }
      }
    }
  }

  private boolean dispatchNext() {
    var claimed = outboxEventRepository.claimNext();
    if (claimed.isEmpty()) {
      return false;
    }

    OutboxEvent event = claimed.get();
    List<OutboxEventHandler> eventHandlers = handlersByEventType.get(event.getEventType());
    if (eventHandlers == null) {
      log.warn("No outbox handler for eventType={} (eventId={}), marking DEAD",
              event.getEventType(), event.getEventId());
      event.markDead("No handler registered");
    } else {
      deliver(event, eventHandlers);
    }
    outboxEventRepository.save(event);
    return true;
  }

  private void deliver(OutboxEvent event, List<OutboxEventHandler> eventHandlers) {
    try {
      delivery.executeWithoutResult(status -> {
        for (OutboxEventHandler handler : eventHandlers) {
          handler.handle(event);
        }
      });
      event.markProcessed();
    } catch (RuntimeException e) {
      log.warn("Outbox event {} ({}) failed on attempt {}",
              event.getEventId(), event.getEventType(), event.getAttempts() + 1, e);
      if (event.getAttempts() + 1 >= MAX_ATTEMPTS) {
        event.markDead(e.getMessage());
      } else {
        Instant next = Instant.now().plus(backoff(event.getAttempts()));
        event.markFailed(e.getMessage(), next);
      }
    }
  }

  private Duration backoff(int attempts) {
    return BASE_BACKOFF.multipliedBy(1L << Math.min(attempts, 6));
  }
}
