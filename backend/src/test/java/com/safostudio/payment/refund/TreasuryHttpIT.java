package com.safostudio.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.provider.crypto.CryptoService;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.treasury.repository.TreasuryRepository;
import com.safostudio.payment.treasury.service.TreasuryService;
import com.safostudio.payment.worker.repository.WorkerClaims;
import com.safostudio.payment.worker.service.ExecutionRunner;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

/** Real independent PSP JVM, authenticated reports and bank payouts, including response loss. */
class TreasuryHttpIT extends RefundFixture {
  static Process child;
  static String origin;
  static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
  static final String KEY = "treasury-http-test-api-key-123456789";
  static final ObjectMapper JSON = new ObjectMapper();
  @Autowired TreasuryService treasury;
  @Autowired TreasuryRepository treasuryStore;
  @Autowired CryptoService crypto;

  @DynamicPropertySource
  static void simulator(DynamicPropertyRegistry properties) throws Exception {
    int port;
    try (var socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }
    origin = "http://127.0.0.1:" + port;
    var directory = Path.of("target", "treasury-http-" + UUID.randomUUID()).toAbsolutePath();
    Files.createDirectories(directory);
    var jar =
        Path.of("..", "mock-providers", "target", "mock-providers-0.0.1-SNAPSHOT.jar")
            .toAbsolutePath()
            .normalize();
    assertTrue(Files.isRegularFile(jar));
    child =
        new ProcessBuilder(
                Path.of(
                        System.getProperty("java.home"),
                        "bin",
                        System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java")
                    .toString(),
                "-jar",
                jar.toString(),
                "--server.port=" + port,
                "--mock-psp.public-url=" + origin,
                "--mock-psp.data-file=" + directory.resolve("state.json"),
                "--mock-psp.lost-response-delay-ms=12000",
                "--logging.level.root=WARN")
            .redirectErrorStream(true)
            .redirectOutput(directory.resolve("simulator.log").toFile())
            .start();
    boolean ready = false;
    for (int i = 0; i < 150; i++) {
      try {
        ready =
            HTTP.send(
                        HttpRequest.newBuilder(URI.create(origin + "/health"))
                            .timeout(Duration.ofSeconds(1))
                            .GET()
                            .build(),
                        HttpResponse.BodyHandlers.discarding())
                    .statusCode()
                == 200;
      } catch (Exception ignored) {
        /* Startup. */
      }
      if (ready) break;
      Thread.sleep(200);
    }
    if (!ready) {
      child.destroyForcibly();
      throw new IllegalStateException("Treasury simulator unavailable");
    }
    properties.add("payment.mock-providers.base-url", () -> origin);
  }

  @AfterAll
  static void stop() throws Exception {
    if (child != null) {
      child.destroy();
      if (!child.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) child.destroyForcibly();
    }
  }

  void configure(String providerKey) throws Exception {
    var perms = new HashSet<>(executor.permissions());
    perms.addAll(
        Set.of(
            "platform:treasury:execute",
            "platform:treasury:read",
            "platform:reconciliation:read",
            "platform:provider_secret:execute",
            "platform:provider_account:read"));
    ownerJdbc()
        .update(
            "UPDATE service_grants SET permissions=?::text[] WHERE id=?",
            "{" + String.join(",", perms) + "}",
            grant);
    executor = TreasuryIT.permissions(executor, perms);
    var fp = new HashSet<>(finance.permissions());
    fp.add("platform:reconciliation:read");
    finance = TreasuryIT.permissions(finance, fp);
    ownerJdbc()
        .update(
            "UPDATE provider_accounts SET provider_id=(SELECT id FROM providers WHERE adapter_key=?) WHERE id=?",
            providerKey + "-mock",
            root);
    var encrypted = crypto.encrypt(KEY, entity + "/SANDBOX/" + root + "/api_key");
    ownerJdbc()
        .update(
            "INSERT INTO provider_credentials(platform_entity_id,environment,provider_account_id,credential_key,ciphertext,key_version) VALUES(?,'SANDBOX',?,'api_key',?,?)",
            entity,
            root,
            encrypted.ciphertext(),
            encrypted.keyVersion());
    ownerJdbc()
        .update(
            "INSERT INTO treasury_policies(provider_account_id,currency,minimum_liquidity,maximum_payout,enabled) VALUES(?,'USD',0,100,true)",
            root);
    var provision =
        Map.of(
            "accountId",
            root,
            "apiKey",
            KEY,
            "webhookSecret",
            "treasury-test-webhook-secret-1234567890123456789");
    var response =
        HTTP.send(
            HttpRequest.newBuilder(URI.create(origin + "/admin/" + providerKey + "/accounts"))
                .header("X-Mock-Admin-Key", "demo-admin-local-only")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(provision)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
  }

  UUID destination() {
    var id =
        ExecutionContexts.call(
            tenant, () -> treasury.destination(binding, "mock-bank:http-usd", "USD"));
    ExecutionContexts.call(
        finance, () -> treasury.reviewDestination(id, 1, "bank-confirmation-123", false));
    return id;
  }

  UUID payout(UUID destination, String key) {
    var p =
        ExecutionContexts.call(
            tenant,
            () -> treasury.request(binding, destination, "60", "USD", key, "HTTP bank payout"));
    var a = ExecutionContexts.call(executor, () -> treasury.prepare(p));
    var hash = tx.read(executor, () -> ledger.approval(a).payloadHash());
    ExecutionContexts.call(finance, () -> treasury.approve(p, hash));
    ExecutionContexts.call(executor, () -> treasury.reserve(p));
    return p;
  }

  void remoteSale(String providerKey) throws Exception {
    String method =
        providerKey.equals("river-bank")
            ? "BANK_TRANSFER"
            : providerKey.equals("orbit-wallet") ? "WALLET" : "CARD";
    ownerJdbc()
        .update(
            "INSERT INTO provider_account_capabilities VALUES(?,'SANDBOX',?,?,'USD',true,true,true,0.01,1000000) ON CONFLICT DO NOTHING",
            entity,
            root,
            method);
    ownerJdbc()
        .update(
            "INSERT INTO merchant_provider_capabilities VALUES(?,'SANDBOX',?,?,'USD',true,true,true) ON CONFLICT DO NOTHING",
            org,
            binding,
            method);
    payment =
        ExecutionContexts.call(
            tenant,
            () ->
                payments.create(
                    new com.safostudio.payment.payment.domain.PaymentCommand(
                        binding,
                        usd("100"),
                        method,
                        "treasury-sale",
                        "treasury-sale",
                        Instant.now()
                            .plusSeconds(3600)
                            .truncatedTo(java.time.temporal.ChronoUnit.MICROS),
                        5000),
                    grant));
    var queue =
        new WorkerClaims(new DriverManagerDataSource(database, "app_worker", runtimePassword));
    var runner = new ExecutionRunner(executions, tx, provider);
    runner.run(queue.claim(service, "SAGA", 60).orElseThrow());
    runner.run(queue.claim(service, "SAGA", 60).orElseThrow());
  }

  @ParameterizedTest
  @ValueSource(strings = {"atlas-card", "river-bank", "orbit-wallet", "summit-pay"})
  void allFourProvidersConfirmBankPayoutAndAuthenticatedImmutableReport(String providerKey)
      throws Exception {
    configure(providerKey);
    remoteSale(providerKey);
    var fundingReport = UUID.randomUUID();
    var reportUntil = Instant.now();
    ExecutionContexts.call(
        finance, () -> treasury.requestImport(root, Instant.EPOCH, reportUntil, fundingReport));
    var treasuryQueue = new DriverManagerDataSource(database, "app_worker", runtimePassword);
    var importWork =
        com.safostudio.payment.treasury.service.TreasuryWorker.next(treasuryQueue, service, grant);
    assertEquals("IMPORT", importWork.action());
    com.safostudio.payment.treasury.service.TreasuryWorker.perform(importWork, treasury);
    ExecutionContexts.call(finance, () -> treasury.approveReport(fundingReport));
    var fundingWork =
        com.safostudio.payment.treasury.service.TreasuryWorker.next(treasuryQueue, service, grant);
    assertEquals("FUND", fundingWork.action());
    com.safostudio.payment.treasury.service.TreasuryWorker.perform(fundingWork, treasury);
    var payout = payout(destination(), "http-payout");
    ExecutionContexts.call(
        executor,
        () -> {
          treasury.execute(payout);
          return null;
        });
    assertEquals(
        "SUCCEEDED",
        ownerJdbc()
            .queryForObject("SELECT state FROM payout_requests WHERE id=?", String.class, payout));
    var report = UUID.randomUUID();
    var until = Instant.now();
    ExecutionContexts.call(
        executor, () -> treasury.importReport(root, report, Instant.EPOCH, until));
    ExecutionContexts.call(
        executor, () -> treasury.importReport(root, report, Instant.EPOCH, until));
    assertEquals(
        2,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM settlement_lines WHERE report_id=?", Integer.class, report));
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM settlement_lines WHERE report_id=? AND kind='PAYOUT' AND outcome='CONFIRMED_SUCCESS'",
                Integer.class,
                report));
  }

  @Test
  void timeoutAfterBankAcceptanceRecoversWithQueryWithoutSecondPayout() throws Exception {
    configure("summit-pay");
    remoteSale("summit-pay");
    var destination = destination();
    var secret =
        crypto.encrypt("TIMEOUT_AFTER_ACCEPT", entity + "/SANDBOX/" + root + "/mock_scenario");
    ownerJdbc()
        .update(
            "INSERT INTO provider_credentials(platform_entity_id,environment,provider_account_id,credential_key,ciphertext,key_version) VALUES(?,'SANDBOX',?,'mock_scenario',?,?)",
            entity,
            root,
            secret.ciphertext(),
            secret.keyVersion());
    var payout = payout(destination, "lost-http");
    ExecutionContexts.call(
        executor,
        () -> {
          treasury.execute(payout);
          return null;
        });
    assertEquals(
        "UNKNOWN",
        ownerJdbc()
            .queryForObject("SELECT state FROM payout_requests WHERE id=?", String.class, payout));
    ownerJdbc().update("UPDATE payout_requests SET next_attempt_at=now() WHERE id=?", payout);
    ExecutionContexts.call(
        executor,
        () -> {
          treasury.execute(payout);
          return null;
        });
    assertEquals(
        "SUCCEEDED",
        ownerJdbc()
            .queryForObject("SELECT state FROM payout_requests WHERE id=?", String.class, payout));
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM payout_observations WHERE payout_id=? AND action='SUBMIT'",
                Integer.class,
                payout));
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM payout_observations WHERE payout_id=? AND action='QUERY'",
                Integer.class,
                payout));
  }
}
