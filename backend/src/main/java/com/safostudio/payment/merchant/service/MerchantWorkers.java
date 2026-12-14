package com.safostudio.payment.merchant.service;

import com.safostudio.payment.merchant.webhook.WebhookDispatcher;
import com.safostudio.payment.merchant.webhook.WebhookQueue;
import com.safostudio.payment.merchant.webhook.WebhookTransport;
import com.safostudio.payment.provider.crypto.CryptoService;
import com.safostudio.payment.provider.service.ProviderExecution;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.worker.service.ExecutionQueue;
import com.safostudio.payment.worker.service.ExecutionRunner;
import com.safostudio.payment.worker.service.ExecutionStore;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Opt-in workers use dedicated queue credentials and owner-provisioned, scoped assignments. */
@Configuration
public class MerchantWorkers {
  private static final int EXECUTION_LANES = 8;

  @Bean(initMethod = "start", destroyMethod = "close")
  @ConditionalOnProperty(name = "payment.merchant.execution.enabled", havingValue = "true")
  Poller merchantExecutionWorker(
      @Value("${spring.datasource.url}") String url,
      @Value("${payment.merchant.worker-password:}") String password,
      @Value("${payment.merchant.execution.service-id}") UUID service,
      List<ExecutionStore> stores,
      ExecutionTransactions transactions,
      ProviderExecution providers) {
    if (service == null)
      throw new IllegalArgumentException("Explicit execution service ID required");
    var queue = new ExecutionQueue(queue(url, password));
    Map<String, ExecutionRunner> runners =
        stores.stream()
            .collect(
                Collectors.toUnmodifiableMap(
                    ExecutionStore::taskType,
                    s -> new ExecutionRunner(s, transactions, providers)));
    return new Poller(
        "merchant-execution",
        EXECUTION_LANES,
        () -> {
          var next = queue.claim(service, 60);
          if (next.isPresent()) {
            var runner = runners.get(next.orElseThrow().taskType());
            if (runner == null) throw new IllegalStateException("Unconfigured execution task type");
            runner.run(next.orElseThrow());
          }
        });
  }

  @Bean(initMethod = "start", destroyMethod = "close")
  @ConditionalOnProperty(name = "payment.merchant.webhooks.enabled", havingValue = "true")
  Poller merchantWebhookWorker(
      @Value("${spring.datasource.url}") String url,
      @Value("${payment.merchant.worker-password:}") String password,
      @Value("${payment.merchant.webhooks.service-id}") UUID service,
      WebhookTransport transport,
      CryptoService crypto) {
    if (service == null) throw new IllegalArgumentException("Explicit webhook service ID required");
    var dispatcher =
        new WebhookDispatcher(new WebhookQueue(queue(url, password)), transport, crypto);
    return new Poller("merchant-webhooks", () -> dispatcher.runOnce(service));
  }

  @Bean(initMethod = "start", destroyMethod = "close")
  @ConditionalOnProperty(name = "payment.notifications.enabled", havingValue = "true")
  Poller organizationNotificationWorker(
      @Value("${spring.datasource.url}") String url,
      @Value("${payment.merchant.worker-password:}") String password,
      @Value("${payment.notifications.service-id}") UUID service) {
    var jdbc = new org.springframework.jdbc.core.JdbcTemplate(queue(url, password));
    return new Poller(
        "organization-notifications",
        () -> jdbc.queryForObject("SELECT process_notification(?)", String.class, service));
  }

  private static DriverManagerDataSource queue(String url, String password) {
    if (password.isBlank())
      throw new IllegalArgumentException("Explicit merchant worker password required");
    return new DriverManagerDataSource(url, "app_worker", password);
  }

  @FunctionalInterface
  interface Work {
    void run() throws SQLException;
  }

  public static final class Poller implements AutoCloseable {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Poller.class);
    private final ScheduledExecutorService executor;
    private final int lanes;
    private final Work work;

    Poller(String name, Work work) {
      this(name, 1, work);
    }

    Poller(String name, int lanes, Work work) {
      this.lanes = lanes;
      this.work = work;
      executor =
          Executors.newScheduledThreadPool(
              lanes, Thread.ofPlatform().daemon().name(name + "-", 1).factory());
    }

    public void start() {
      for (int lane = 0; lane < lanes; lane++)
        executor.scheduleWithFixedDelay(new Cycle(), 0, 250, TimeUnit.MILLISECONDS);
    }

    private final class Cycle implements Runnable {
      private int failures;
      private long retryAt;

      @Override
      public void run() {
        if (failures > 0 && System.nanoTime() - retryAt < 0) return;
        try {
          work.run();
          failures = 0;
        } catch (SQLException | RuntimeException failure) {
          failures = Math.clamp(failures + 1, 0, 6);
          retryAt =
              System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.clamp(1L << failures, 0L, 60L));
          LOG.warn("Merchant worker cycle failed; durable claim will be retried");
        }
      }
    }

    @Override
    public void close() {
      executor.shutdownNow();
    }
  }
}
