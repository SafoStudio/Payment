package com.safostudio.payment.operations;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ConditionalOnProperty(name = "payment.operations.metrics-enabled", havingValue = "true")
public class OperationsMetrics implements MeterBinder {
  private static final List<String> METRICS =
      List.of(
          "queue_lag_seconds",
          "unknown_payments",
          "unknown_refunds",
          "accounting_exceptions",
          "dead_webhook_deliveries",
          "open_reconciliation_cases",
          "saturated_provider_accounts",
          "notification_dead",
          "notification_ignored",
          "notification_failures",
          "notification_lag_seconds",
          "snapshot_up");
  private static final long CACHE_NANOS = Duration.ofSeconds(15).toNanos();

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transaction;
  private Map<String, Double> values = Map.of();
  private long refreshedAt;
  private boolean initialized;

  OperationsMetrics(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
    this.jdbc = jdbc;
    transaction = new TransactionTemplate(transactions);
    transaction.setReadOnly(true);
    transaction.setTimeout(3);
  }

  @Override
  public void bindTo(MeterRegistry registry) {
    for (String metric : METRICS)
      Gauge.builder("payment.operations." + metric, this, snapshot -> snapshot.value(metric))
          .register(registry);
  }

  private synchronized double value(String metric) {
    var now = System.nanoTime();
    if (!initialized || now - refreshedAt >= CACHE_NANOS) refresh();
    return values.getOrDefault(metric, Double.NaN);
  }

  private void refresh() {
    var snapshot = new HashMap<String, Double>();
    collect("SELECT * FROM operations_health_snapshot()", snapshot);
    collect("SELECT * FROM notification_health_snapshot()", snapshot);
    boolean complete =
        METRICS.stream().allMatch(name -> "snapshot_up".equals(name) || snapshot.containsKey(name));
    snapshot.put("snapshot_up", complete ? 1.0 : 0.0);
    values = Map.copyOf(snapshot);
    refreshedAt = System.nanoTime();
    initialized = true;
  }

  private void collect(String query, Map<String, Double> snapshot) {
    try {
      var rows =
          transaction.execute(
              status ->
                  jdbc.query(
                      query,
                      result -> {
                        var samples = new HashMap<String, Double>();
                        while (result.next())
                          samples.put(result.getString("metric"), result.getDouble("value"));
                        return samples;
                      }));
      if (rows != null) snapshot.putAll(rows);
    } catch (DataAccessException | TransactionException unavailable) {
      // Missing samples report NaN and lower snapshot_up for this cache interval.
    }
  }
}
