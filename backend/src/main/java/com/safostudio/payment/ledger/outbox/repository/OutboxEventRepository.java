package com.safostudio.payment.ledger.outbox.repository;

import com.safostudio.payment.ledger.outbox.domain.OutboxEvent;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface OutboxEventRepository extends CrudRepository<OutboxEvent, UUID> {

  Optional<OutboxEvent> findByEventId(UUID eventId);

  @Query(
      """
      SELECT * FROM outbox_events
      WHERE status IN ('PENDING', 'FAILED')
        AND next_attempt_at <= now()
      ORDER BY next_attempt_at, created_at, id
      LIMIT 1
      FOR UPDATE SKIP LOCKED
      """)
  Optional<OutboxEvent> claimNext();
}
