package com.safostudio.payment.routing.repository;

import com.safostudio.payment.shared.security.DataScope;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY, readOnly = true)
public class RoutingReadRepository {
  private static final ObjectMapper JSON = new ObjectMapper();

  private final JdbcTemplate jdbc;

  public enum Reason {
    EXPLICIT_BINDING,
    PRIORITY_RULE,
    PRIMARY_NOT_EXECUTED
  }

  public record Route(
      UUID bindingId, String adapter, UUID ruleId, String ruleVersion, Integer priority) {}

  public record Explanation(
      UUID paymentId,
      int snapshotVersion,
      String configurationVersion,
      Reason reason,
      Route primary,
      Route fallback,
      UUID activeBindingId) {}

  public record Metrics(
      UUID accountId,
      String adapter,
      String operationKind,
      int approvals,
      int declines,
      int submissions,
      int technicalErrors,
      Double p50Millis,
      Double p95Millis) {}

  public Optional<Explanation> payment(UUID paymentId) {
    var scope = DataScope.tenant();
    return jdbc
        .query(
            """
            SELECT routing_snapshot::text AS routing_snapshot, merchant_provider_account_id AS active_binding
            FROM payment_operations
            WHERE organization_id=? AND environment=? AND payment_id=?
              AND tenant_allowed(organization_id,environment,'org:payment:read')
            """,
            (r, n) -> {
              var snapshot = JSON.readTree(r.getString("routing_snapshot"));
              var primary = route(snapshot);
              var fallbackSnapshot = snapshot.path("fallback");
              var fallback = fallbackSnapshot.isObject() ? route(fallbackSnapshot) : null;
              var active = r.getObject("active_binding", UUID.class);
              var reason =
                  fallback != null && active.equals(fallback.bindingId())
                      ? Reason.PRIMARY_NOT_EXECUTED
                      : Reason.valueOf(snapshot.path("selection").asString());
              return new Explanation(
                  paymentId,
                  snapshot.path("version").asInt(),
                  snapshot.path("configurationVersion").asString(null),
                  reason,
                  primary,
                  fallback,
                  active);
            },
            scope.id(),
            scope.environment().name(),
            paymentId)
        .stream()
        .findFirst();
  }

  public List<Metrics> metrics() {
    var scope = DataScope.tenant();
    return jdbc.query(
        """
        SELECT provider_account_id, adapter_key, operation_kind,
          count(DISTINCT attempt_id) FILTER (WHERE outcome='CONFIRMED_SUCCESS') AS approvals,
          count(DISTINCT attempt_id) FILTER (WHERE outcome='FINAL_DECLINE') AS declines,
          count(*) FILTER (WHERE dispatch_action='SUBMIT') AS submissions,
          count(*) FILTER (WHERE dispatch_action='SUBMIT'
            AND outcome IN ('UNKNOWN','TRANSIENT_FAILURE','CONFIGURATION_ERROR')) AS technical_errors,
          percentile_disc(0.50) WITHIN GROUP (ORDER BY elapsed_ms)
            FILTER (WHERE dispatch_action='SUBMIT') AS p50_ms,
          percentile_disc(0.95) WITHIN GROUP (ORDER BY elapsed_ms)
            FILTER (WHERE dispatch_action='SUBMIT') AS p95_ms
        FROM provider_execution_measurements
        WHERE organization_id=? AND environment=?
          AND observed_at>=statement_timestamp()-interval '24 hours'
          AND observed_at<=statement_timestamp()
        GROUP BY provider_account_id,adapter_key,operation_kind
        ORDER BY adapter_key,provider_account_id,operation_kind
        """,
        (r, n) ->
            new Metrics(
                r.getObject("provider_account_id", UUID.class),
                r.getString("adapter_key"),
                r.getString("operation_kind"),
                r.getInt("approvals"),
                r.getInt("declines"),
                r.getInt("submissions"),
                r.getInt("technical_errors"),
                percentile(r, "p50_ms"),
                percentile(r, "p95_ms")),
        scope.id(),
        scope.environment().name());
  }

  private static Route route(JsonNode snapshot) {
    var ruleId = snapshot.path("ruleId").asString(null);
    var priority = snapshot.path("priority");
    return new Route(
        UUID.fromString(snapshot.path("bindingId").asString()),
        snapshot.path("adapter").asString(),
        ruleId == null ? null : UUID.fromString(ruleId),
        snapshot.path("ruleVersion").asString(null),
        priority.isNumber() ? priority.asInt() : null);
  }

  private static Double percentile(ResultSet row, String column) throws SQLException {
    double value = row.getDouble(column);
    return row.wasNull() ? null : value;
  }
}
