package com.safostudio.payment.merchant.repository;

import com.safostudio.payment.shared.security.DataScope;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class MerchantWebhookRepository {
  private final JdbcTemplate jdbc;

  public record Endpoint(
      UUID id,
      String url,
      List<String> subscriptions,
      boolean enabled,
      int signingVersion,
      String version,
      String createdAt) {}

  public record Delivery(
      UUID id,
      UUID endpointId,
      UUID eventId,
      String eventType,
      String state,
      int attemptCount,
      int replayCount,
      String nextAttemptAt,
      Integer lastStatus,
      String lastErrorCode,
      String deliveredAt,
      String createdAt) {}

  public record Attempt(
      UUID id,
      UUID deliveryId,
      String fence,
      int signingVersion,
      String startedAt,
      String completedAt,
      Integer httpStatus,
      String errorCode,
      String outcome) {}

  public List<Endpoint> endpoints() {
    var scope = DataScope.tenant();
    return jdbc.query(
        "SELECT * FROM merchant_webhook_endpoints WHERE organization_id=? AND environment=? ORDER BY created_at DESC,id DESC LIMIT 100",
        this::mapEndpoint,
        scope.id(),
        scope.environment().name());
  }

  public Endpoint endpoint(UUID id) {
    return jdbc.queryForObject(
        "SELECT * FROM merchant_webhook_endpoints WHERE id=?", this::mapEndpoint, id);
  }

  public void create(
      UUID id, String url, List<String> events, String encrypted, int masterVersion) {
    jdbc.queryForObject(
        "SELECT merchant_webhook_create(?,?,?::text[],?,?)",
        UUID.class,
        id,
        url,
        "{" + String.join(",", events) + "}",
        encrypted,
        masterVersion);
  }

  public int configure(
      UUID id, long expectedVersion, boolean enabled, String encrypted, Integer masterVersion) {
    Integer result =
        jdbc.queryForObject(
            "SELECT merchant_webhook_configure(?,?,?,?,?)",
            Integer.class,
            id,
            expectedVersion,
            enabled,
            encrypted,
            masterVersion);
    if (result == null) throw new IllegalStateException("Webhook configure returned no result");
    return result;
  }

  public boolean replay(UUID id) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject("SELECT merchant_webhook_replay(?)", Boolean.class, id));
  }

  public List<Delivery> deliveries(DataScope.Cursor after) {
    var scope = DataScope.tenant();
    if (after != null) after.require("merchant-webhooks");
    return jdbc.query(
        "SELECT * FROM merchant_webhook_history WHERE organization_id=? AND environment=? AND (?::timestamptz IS NULL OR (created_at,id)<(?::timestamptz,?::uuid)) ORDER BY created_at DESC,id DESC LIMIT 51",
        (r, n) ->
            new Delivery(
                r.getObject("id", UUID.class),
                r.getObject("endpoint_id", UUID.class),
                r.getObject("event_id", UUID.class),
                r.getString("event_type"),
                r.getString("state"),
                r.getInt("attempt_count"),
                r.getInt("replay_count"),
                time(r, "next_attempt_at"),
                r.getObject("last_status", Integer.class),
                r.getString("last_error_code"),
                time(r, "delivered_at"),
                time(r, "created_at")),
        scope.id(),
        scope.environment().name(),
        after == null ? null : Timestamp.from(after.createdAt()),
        after == null ? null : Timestamp.from(after.createdAt()),
        after == null ? null : after.id());
  }

  public List<Attempt> attempts(UUID delivery) {
    return jdbc.query(
        "SELECT * FROM merchant_webhook_attempt_history WHERE delivery_id=? ORDER BY fence DESC LIMIT 48",
        (r, n) ->
            new Attempt(
                r.getObject("id", UUID.class),
                r.getObject("delivery_id", UUID.class),
                r.getString("fence"),
                r.getInt("signing_version"),
                time(r, "started_at"),
                time(r, "completed_at"),
                r.getObject("http_status", Integer.class),
                r.getString("error_code"),
                r.getString("outcome")),
        delivery);
  }

  private Endpoint mapEndpoint(ResultSet r, int index) throws SQLException {
    var array = r.getArray("subscriptions");
    try {
      return new Endpoint(
          r.getObject("id", UUID.class),
          r.getString("url"),
          List.of((String[]) array.getArray()),
          r.getBoolean("enabled"),
          r.getInt("signing_version"),
          r.getString("version"),
          time(r, "created_at"));
    } finally {
      array.free();
    }
  }

  private static String time(ResultSet r, String column) throws SQLException {
    var value = r.getTimestamp(column);
    return value == null ? null : value.toInstant().toString();
  }
}
