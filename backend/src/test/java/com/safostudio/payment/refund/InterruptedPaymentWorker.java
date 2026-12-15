package com.safostudio.payment.refund;

import com.safostudio.payment.PaymentApplication;
import com.safostudio.payment.payment.repository.PaymentExecutionRepository;
import com.safostudio.payment.provider.service.ProviderExecution;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.worker.repository.WorkerClaims;
import com.safostudio.payment.worker.service.ExecutionRunner;
import java.util.UUID;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Disposable test JVM. Exit after the provider call and before the result transaction. */
public final class InterruptedPaymentWorker {
  public static final int LOST_RESULT_EXIT = 83;

  private InterruptedPaymentWorker() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("spring.devtools.restart.enabled", "false");
    try (var app =
        SpringApplication.run(
            PaymentApplication.class,
            "--spring.config.location=classpath:application-access-test.yaml",
            "--spring.profiles.active=access-test",
            "--spring.flyway.enabled=false",
            "--payment.mock-providers.base-url=" + args[0])) {
      var env = app.getEnvironment();
      var database = env.getRequiredProperty("spring.datasource.url");
      if (!database.endsWith("/payment_test"))
        throw new IllegalStateException("Test database required");
      var queue =
          new WorkerClaims(
              new DriverManagerDataSource(
                  database, "app_worker", env.getRequiredProperty("spring.datasource.password")));
      var lease = queue.claim(UUID.fromString(args[1]), "SAGA", 10).orElseThrow();
      if (!lease.aggregateId().equals(UUID.fromString(args[2])))
        throw new IllegalStateException("Unexpected payment");
      new ExecutionRunner(
              app.getBean(PaymentExecutionRepository.class),
              app.getBean(ExecutionTransactions.class),
              app.getBean(ProviderExecution.class),
              boundary -> {
                if (boundary == ExecutionRunner.Boundary.AFTER_PROVIDER)
                  Runtime.getRuntime().halt(LOST_RESULT_EXIT);
              })
          .run(lease);
    }
  }
}
