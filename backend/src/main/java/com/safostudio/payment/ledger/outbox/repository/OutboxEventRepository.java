package com.safostudio.payment.ledger.outbox.repository;

import com.safostudio.payment.shared.security.DataScope;
import com.safostudio.payment.shared.security.ExecutionContexts;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class OutboxEventRepository {
  private final JdbcTemplate jdbc;

  public record Event(
      UUID id,
      DataScope scope,
      String eventType,
      int schemaVersion,
      String aggregateType,
      UUID aggregateId,
      long aggregateVersion,
      String actorKind,
      UUID actorId,
      String correlationId,
      String causationId,
      String payload,
      java.time.Instant createdAt) {}

  public UUID append(
      String aggregateType,
      UUID aggregate,
      long version,
      String eventType,
      int schemaVersion,
      String payload) {
    var s = DataScope.current();
    var c = ExecutionContexts.require();
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO outbox_events(id,scope_kind,scope_id,organization_id,platform_entity_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,causation_id,payload) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb)",
        id,
        s.kind().name(),
        s.id(),
        c.organizationId(),
        c.platformEntityId(),
        s.environment().name(),
        eventType,
        schemaVersion,
        aggregateType,
        aggregate,
        version,
        c.actor().name(),
        c.actorId(),
        c.correlationId(),
        c.causationId(),
        payload);
    return id;
  }

  public Optional<Event> find(UUID id) {
    var s = DataScope.current();
    return jdbc
        .query(
            "SELECT * FROM outbox_events WHERE scope_kind=? AND scope_id=? AND environment=? AND id=?",
            (r, n) ->
                new Event(
                    r.getObject("id", UUID.class),
                    s,
                    r.getString("event_type"),
                    r.getInt("schema_version"),
                    r.getString("aggregate_type"),
                    r.getObject("aggregate_id", UUID.class),
                    r.getLong("aggregate_version"),
                    r.getString("actor_kind"),
                    r.getObject("actor_id", UUID.class),
                    r.getString("correlation_id"),
                    r.getString("causation_id"),
                    r.getString("payload"),
                    r.getTimestamp("created_at").toInstant()),
            s.kind().name(),
            s.id(),
            s.environment().name(),
            id)
        .stream()
        .findFirst();
  }
}
