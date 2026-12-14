package com.safostudio.payment.worker.repository;

import com.safostudio.payment.shared.security.DataScope;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.worker.domain.WorkerLease;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/** Explicitly provisioned queue connection, deliberately not an application/HTTP bean. */
public final class WorkerClaims {
  private final DataSource queue;

  public WorkerClaims(DataSource queue) {
    this.queue = queue;
  }

  public Optional<WorkerLease> claim(UUID service, String kind, int leaseSeconds)
      throws SQLException {
    return claim(service, kind, leaseSeconds, false);
  }

  public Optional<WorkerLease> claimMerchant(UUID service, int leaseSeconds) throws SQLException {
    return claim(service, "SAGA", leaseSeconds, true);
  }

  private Optional<WorkerLease> claim(UUID service, String kind, int leaseSeconds, boolean merchant)
      throws SQLException {
    try (var connection = queue.getConnection()) {
      connection.setAutoCommit(false);
      try {
        try (var identity = connection.createStatement();
            var rows = identity.executeQuery("SELECT current_user")) {
          if (!rows.next() || !"app_worker".equals(rows.getString(1)))
            throw new SQLException("Dedicated app_worker credential required");
        }
        WorkerLease result = null;
        try (var statement =
            connection.prepareStatement(
                merchant
                    ? "SELECT * FROM claim_merchant_execution_task(?,?,?)"
                    : "SELECT * FROM claim_worker_task(?,?,?)")) {
          statement.setObject(1, service);
          statement.setString(2, kind);
          statement.setInt(3, leaseSeconds);
          try (var r = statement.executeQuery()) {
            if (r.next()) {
              var permissions = r.getArray("permissions");
              try {
                result =
                    new WorkerLease(
                        r.getObject("id", UUID.class),
                        new DataScope(
                            ExecutionContext.Scope.valueOf(r.getString("scope_kind")),
                            r.getObject("scope_id", UUID.class),
                            ExecutionContext.Environment.valueOf(r.getString("environment"))),
                        r.getString("task_kind"),
                        r.getString("task_type"),
                        r.getObject("aggregate_id", UUID.class),
                        r.getObject("service_grant_id", UUID.class),
                        r.getObject("service_id", UUID.class),
                        r.getLong("grant_version"),
                        Set.copyOf(Arrays.asList((String[]) permissions.getArray())),
                        r.getString("correlation_id"),
                        r.getString("causation_id"),
                        r.getObject("lease_token", UUID.class),
                        r.getTimestamp("lease_until").toInstant(),
                        r.getLong("fence"));
              } finally {
                permissions.free();
              }
            }
          }
        }
        connection.commit();
        return Optional.ofNullable(result);
      } catch (SQLException | RuntimeException error) {
        try {
          connection.rollback();
        } catch (SQLException rollbackFailure) {
          error.addSuppressed(rollbackFailure);
        }
        throw error;
      }
    }
  }
}
