package com.safostudio.payment.merchant.webhook;

import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.NonNull;

/**
 * Queue credential only. No business-table grants, tenant scope installation or application bean.
 */
public final class WebhookQueue {
  private final DataSource queue;

  public WebhookQueue(DataSource queue) {
    this.queue = queue;
  }

  public record Claim(
      UUID deliveryId,
      UUID eventId,
      UUID endpointId,
      UUID organizationId,
      Environment environment,
      String url,
      String body,
      String ciphertext,
      int masterVersion,
      int signingVersion,
      UUID leaseToken,
      long fence) {
    @Override
    public @NonNull String toString() {
      return "WebhookClaim[deliveryId=" + deliveryId + ", payload=REDACTED]";
    }
  }

  public Optional<Claim> claim(UUID worker) throws SQLException {
    return transaction(
        c -> {
          try (var statement =
              c.prepareStatement(
                  "SELECT delivery_id,event_id,endpoint_id,organization_id,environment,url,body,ciphertext,master_version,signing_version,lease_token,fence FROM merchant_webhook_claim(?)")) {
            statement.setObject(1, worker);
            try (var r = statement.executeQuery()) {
              if (!r.next()) return Optional.empty();
              return Optional.of(
                  new Claim(
                      r.getObject("delivery_id", UUID.class),
                      r.getObject("event_id", UUID.class),
                      r.getObject("endpoint_id", UUID.class),
                      r.getObject("organization_id", UUID.class),
                      Environment.valueOf(r.getString("environment")),
                      r.getString("url"),
                      r.getString("body"),
                      r.getString("ciphertext"),
                      r.getInt("master_version"),
                      r.getInt("signing_version"),
                      r.getObject("lease_token", UUID.class),
                      r.getLong("fence")));
            }
          }
        });
  }

  public boolean current(UUID worker, Claim claim) throws SQLException {
    return transaction(
        c -> {
          try (var statement = c.prepareStatement("SELECT merchant_webhook_current(?,?,?,?)")) {
            statement.setObject(1, worker);
            statement.setObject(2, claim.deliveryId());
            statement.setObject(3, claim.leaseToken());
            statement.setLong(4, claim.fence());
            try (var r = statement.executeQuery()) {
              return r.next() && r.getBoolean(1);
            }
          }
        });
  }

  public boolean finish(UUID worker, Claim claim, WebhookTransport.Result result)
      throws SQLException {
    return transaction(
        c -> {
          try (var statement =
              c.prepareStatement("SELECT merchant_webhook_finish(?,?,?,?,?,?,?)")) {
            statement.setObject(1, worker);
            statement.setObject(2, claim.deliveryId());
            statement.setObject(3, claim.leaseToken());
            statement.setLong(4, claim.fence());
            statement.setObject(5, result.status());
            statement.setString(6, result.error());
            statement.setInt(7, result.retrySeconds());
            try (var r = statement.executeQuery()) {
              return r.next() && r.getBoolean(1);
            }
          }
        });
  }

  @FunctionalInterface
  private interface Work<T> {
    T apply(Connection connection) throws SQLException;
  }

  private <T> T transaction(Work<T> action) throws SQLException {
    try (var connection = queue.getConnection()) {
      connection.setAutoCommit(false);
      try {
        try (var check = connection.createStatement();
            var row = check.executeQuery("SELECT current_user")) {
          if (!row.next() || !"app_worker".equals(row.getString(1)))
            throw new SQLException("Dedicated app_worker credential required");
        }
        T result = action.apply(connection);
        connection.commit();
        return result;
      } catch (SQLException | RuntimeException error) {
        connection.rollback();
        throw error;
      }
    }
  }
}
