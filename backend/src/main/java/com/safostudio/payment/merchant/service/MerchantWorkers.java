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

/**
 * Both opt-in workers use dedicated queue credentials and owner-provisioned, scoped assignments.
 */
@Configuration
public class MerchantWorkers {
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
    private final Work work;
    private int failures;
    private long retryAt;

    Poller(String name, Work work) {
      this.work = work;
      executor =
          Executors.newSingleThreadScheduledExecutor(
              Thread.ofPlatform().daemon().name(name).factory());
    }

    public void start() {
      executor.scheduleWithFixedDelay(
          () -> {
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
          },
          0,
          250,
          TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
      executor.shutdownNow();
    }
  }
}
