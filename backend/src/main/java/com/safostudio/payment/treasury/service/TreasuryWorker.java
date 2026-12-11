package com.safostudio.payment.treasury.service;

import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import java.time.Instant;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Opt-in queue login selects only the exact owner-provisioned sandbox service grant. */
@Configuration
public class TreasuryWorker {
  @Bean(initMethod = "start", destroyMethod = "close")
  @ConditionalOnProperty(name = "payment.treasury.enabled", havingValue = "true")
  Poller treasuryPoller(
      @Value("${spring.datasource.url}") String url,
      @Value("${payment.treasury.worker-password}") String password,
      @Value("${payment.treasury.service-id}") UUID service,
      @Value("${payment.treasury.grant-id}") UUID grant,
      TreasuryService treasury) {
    if (password.isBlank())
      throw new IllegalArgumentException("Dedicated app_worker password required");
    return new Poller(
        new DriverManagerDataSource(url, "app_worker", password), service, grant, treasury);
  }

  public record Work(
      UUID id, String action, ExecutionContext context, UUID account, Long from, Long until) {}

  public static Work next(DataSource queue, UUID service, UUID grant) throws java.sql.SQLException {
    try (var connection = queue.getConnection()) {
      connection.setAutoCommit(false);
      try (var statement =
          connection.prepareStatement(
              """
              SELECT item_id,
                     action,
                     permissions,
                     platform_entity_id,
                     grant_version,
                     service_grant_id,
                     account_id,
                     period_from,
                     period_until
                FROM treasury_next(?, ?)
              """)) {
        statement.setObject(1, service);
        statement.setObject(2, grant);
        Work work = null;
        try (var row = statement.executeQuery()) {
          if (row.next()) {
            var array = row.getArray("permissions");
            Set<String> permissions;
            try {
              permissions =
                  array == null ? Set.of() : Set.copyOf(Arrays.asList((String[]) array.getArray()));
            } finally {
              if (array != null) array.free();
            }

            Long grantVersion = row.getObject("grant_version", Long.class);
            if (grantVersion == null) {
              throw new IllegalStateException(
                  "treasury_next returned NULL grant_version for item "
                      + row.getObject("item_id", UUID.class));
            }

            var context =
                new ExecutionContext(
                    ExecutionContext.Scope.PLATFORM,
                    ExecutionContext.Actor.SERVICE,
                    service,
                    null,
                    0,
                    null,
                    row.getObject("platform_entity_id", UUID.class),
                    ExecutionContext.Environment.SANDBOX,
                    permissions,
                    grantVersion,
                    "treasury-" + UUID.randomUUID(),
                    null,
                    row.getObject("service_grant_id", UUID.class),
                    null,
                    null,
                    null);
            work =
                new Work(
                    row.getObject("item_id", UUID.class),
                    row.getString("action"),
                    context,
                    row.getObject("account_id", UUID.class),
                    row.getObject("period_from", Long.class),
                    row.getObject("period_until", Long.class));
          }
        }
        connection.commit();
        return work;
      } catch (java.sql.SQLException | RuntimeException failure) {
        connection.rollback();
        throw failure;
      }
    }
  }

  public static void perform(Work work, TreasuryService treasury) {
    ExecutionContexts.call(
        work.context(),
        () -> {
          try {
            switch (work.action()) {
              case "PREPARE" -> treasury.prepare(work.id());
              case "RESERVE" -> treasury.reserve(work.id());
              case "EXECUTE" -> treasury.execute(work.id());
              case "RECOVERY" -> treasury.postRecovery(work.id());
              case "REPAIR" -> treasury.repair(work.id());
              case "REFRESH" -> treasury.refreshCase(work.id());
              case "FUND" -> treasury.fundReport(work.id());
              case "IMPORT" -> {
                if (work.account() == null || work.from() == null || work.until() == null) {
                  throw new IllegalStateException(
                      "IMPORT work " + work.id() + " is missing account/period bounds");
                }
                treasury.importReport(
                    work.account(),
                    work.id(),
                    Instant.ofEpochMilli(work.from()),
                    Instant.ofEpochMilli(work.until()));
                treasury.completeImport(work.id());
              }
              default -> throw new IllegalStateException("Unknown treasury work: " + work.action());
            }
          } catch (RuntimeException failure) {
            try {
              treasury.defer(work.id());
            } catch (RuntimeException deferFailure) {
              failure.addSuppressed(deferFailure);
            }
            throw failure;
          }
          return null;
        });
  }

  public static final class Poller implements AutoCloseable {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Poller.class);
    private final ScheduledExecutorService executor =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("sandbox-treasury").factory());
    private final DataSource queue;
    private final UUID service;
    private final UUID grant;
    private final TreasuryService treasury;

    public Poller(DataSource queue, UUID service, UUID grant, TreasuryService treasury) {
      this.queue = queue;
      this.service = service;
      this.grant = grant;
      this.treasury = treasury;
    }

    public void start() {
      executor.scheduleWithFixedDelay(
          () -> {
            try {
              var work = next(queue, service, grant);
              if (work != null) perform(work, treasury);
            } catch (Exception failure) {
              LOG.atWarn()
                  .addKeyValue("errorType", failure.getClass().getSimpleName())
                  .log("Sandbox treasury cycle deferred; durable state retained");
            }
          },
          0,
          1000,
          TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
      executor.shutdownNow();
    }
  }
}
