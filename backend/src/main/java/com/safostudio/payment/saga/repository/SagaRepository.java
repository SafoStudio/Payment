package com.safostudio.payment.saga.repository;

import com.safostudio.payment.saga.domain.SagaInstance;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface SagaRepository extends CrudRepository<SagaInstance, UUID> {

  @Modifying
  @Query("""
      UPDATE saga_instances
      SET next_attempt_at = now(), timeout_at = :timeoutAt, updated_at = now(), version = version + 1
      WHERE aggregate_type = :aggregateType AND aggregate_id = :aggregateId AND saga_type = :sagaType
        AND status = 'RUNNING' AND current_step = 'INITIATE' AND next_attempt_at IS NULL
      """)
  void enqueue(
          @Param("sagaType") String sagaType,
          @Param("aggregateType") String aggregateType,
          @Param("aggregateId") UUID aggregateId,
          @Param("timeoutAt") Instant timeoutAt
  );

  @Query("""
      SELECT * FROM saga_instances
      WHERE saga_type IN (:sagaTypes)
        AND status = 'RUNNING'
        AND (next_attempt_at <= now() OR timeout_at <= now())
      ORDER BY LEAST(next_attempt_at, timeout_at), created_at, id
      LIMIT 1
      FOR UPDATE SKIP LOCKED
      """)
  Optional<SagaInstance> claimNext(@Param("sagaTypes") Collection<String> sagaTypes);
}
