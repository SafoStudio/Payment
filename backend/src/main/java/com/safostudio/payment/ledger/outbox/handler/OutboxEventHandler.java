package com.safostudio.payment.ledger.outbox.handler;

import com.safostudio.payment.ledger.outbox.domain.OutboxEvent;

import java.util.List;

public interface OutboxEventHandler {

  List<String> supportedEventTypes();

  /**
   * Applies the event in the publisher's JDBC transaction.
   * Implementations must join that transaction and tolerate delivery of the same event ID.
   */
  void handle(OutboxEvent event);
}
