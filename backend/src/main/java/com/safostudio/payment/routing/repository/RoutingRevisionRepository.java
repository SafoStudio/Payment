package com.safostudio.payment.routing.repository;

import com.safostudio.payment.shared.security.DataScope;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class RoutingRevisionRepository {
  private static final ObjectMapper JSON = new ObjectMapper();
  private final JdbcTemplate jdbc;

  public record Edit(UUID id, int priority, boolean enabled) {}

  public record Revision(
      UUID id, UUID baseGeneration, boolean published, boolean active, boolean canPublish) {}

  public record Choice(
      UUID paymentId,
      UUID beforeBinding,
      UUID afterBinding,
      String beforeAdapter,
      String afterAdapter,
      String reason) {}

  public UUID save(List<Edit> edits) {
    var s = DataScope.tenant();
    return jdbc.queryForObject(
        "SELECT save_routing_draft(?,?,?::jsonb)",
        UUID.class,
        s.id(),
        s.environment().name(),
        JSON.writeValueAsString(edits));
  }

  public UUID apply(UUID id, boolean undo) {
    var s = DataScope.tenant();
    return jdbc.queryForObject(
        "SELECT apply_routing_revision(?,?,?,?)",
        UUID.class,
        s.id(),
        s.environment().name(),
        id,
        undo);
  }

  public List<Revision> history() {
    var s = DataScope.tenant();
    return jdbc.query(
        """
        SELECT v.id,v.base_generation,v.published_at IS NOT NULL AS published,
          v.id=g.generation AS active,v.published_at IS NULL AND
          v.base_generation=coalesce(g.generation,'00000000-0000-0000-0000-000000000000'::uuid) AS ready
        FROM routing_revisions v LEFT JOIN routing_generations g USING(organization_id,environment)
        WHERE v.organization_id=? AND v.environment=? ORDER BY v.created_at DESC,v.id DESC LIMIT 100
        """,
        (r, n) ->
            new Revision(
                r.getObject("id", UUID.class),
                r.getObject("base_generation", UUID.class),
                r.getBoolean("published"),
                r.getBoolean("active"),
                r.getBoolean("ready")),
        s.id(),
        s.environment().name());
  }

  public boolean exists(UUID revision) {
    var s = DataScope.tenant();
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS(SELECT FROM routing_revisions WHERE organization_id=? AND environment=? AND id=?)",
            Boolean.class,
            s.id(),
            s.environment().name(),
            revision));
  }

  public List<Choice> simulate(UUID revision, int limit) {
    var s = DataScope.tenant();
    return jdbc.query(
        """
        WITH revision AS (SELECT before_rules,proposed_rules FROM routing_revisions
          WHERE id=? AND organization_id=? AND environment=?),
        candidates AS MATERIALIZED (
          SELECT a.id,a.binding,a.method,a.currency,b.priority AS old_priority,b.enabled AS old_enabled,
                 a.priority AS new_priority,a.enabled AS new_enabled
          FROM revision v,
            jsonb_to_recordset(v.proposed_rules) a(id uuid,binding uuid,method text,currency text,priority integer,enabled boolean)
            JOIN jsonb_to_recordset(v.before_rules) b(id uuid,priority integer,enabled boolean) USING(id)
          WHERE a.enabled OR b.enabled),
        sample AS (SELECT o.payment_id AS id,o.method,o.currency,o.amount,p.created_at
           FROM payments p JOIN payment_operations o ON o.payment_id=p.id
           WHERE p.organization_id=? AND p.environment=? AND o.organization_id=p.organization_id
             AND o.environment=p.environment AND o.routing_snapshot->>'selection'='PRIORITY_RULE'
           ORDER BY p.created_at DESC,p.id DESC LIMIT ?)
        SELECT p.id,choice.old_binding,choice.new_binding,choice.old_adapter,choice.new_adapter,choice.reason
        FROM sample p CROSS JOIN LATERAL (
          WITH eligible AS MATERIALIZED (
            SELECT r.*,e.adapter_key FROM candidates r CROSS JOIN LATERAL
              provider_binding_eligibility(r.binding,'SALE',p.method,p.currency,p.amount) e
            WHERE r.method=p.method AND r.currency=p.currency AND e.eligible),
          old_route AS (SELECT * FROM eligible WHERE old_enabled ORDER BY old_priority,id LIMIT 1),
          new_route AS (SELECT * FROM eligible WHERE new_enabled ORDER BY new_priority,id LIMIT 1)
          SELECT (SELECT binding FROM old_route) old_binding,(SELECT binding FROM new_route) new_binding,
            (SELECT adapter_key FROM old_route) old_adapter,(SELECT adapter_key FROM new_route) new_adapter,
            CASE WHEN (SELECT binding FROM old_route) IS NOT DISTINCT FROM (SELECT binding FROM new_route)
                   THEN 'UNCHANGED'
                 WHEN NOT EXISTS(SELECT FROM new_route) THEN 'NO_ELIGIBLE_RULE'
                 WHEN NOT (SELECT old_enabled FROM new_route) THEN 'RULE_ENABLED'
                 WHEN NOT (SELECT new_enabled FROM old_route) THEN 'RULE_DISABLED'
                 ELSE 'PRIORITY_CHANGED' END AS reason
        ) choice ORDER BY p.created_at DESC,p.id DESC
        """,
        (r, n) ->
            new Choice(
                r.getObject("id", UUID.class),
                r.getObject("old_binding", UUID.class),
                r.getObject("new_binding", UUID.class),
                r.getString("old_adapter"),
                r.getString("new_adapter"),
                r.getString("reason")),
        revision,
        s.id(),
        s.environment().name(),
        s.id(),
        s.environment().name(),
        limit);
  }
}
