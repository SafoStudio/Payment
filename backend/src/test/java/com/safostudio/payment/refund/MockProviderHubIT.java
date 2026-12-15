package com.safostudio.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.merchant.service.ApiKeyAuthentication;
import com.safostudio.payment.merchant.service.ApiKeys;
import com.safostudio.payment.merchant.service.MerchantCommands;
import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.payment.domain.PaymentCommand;
import com.safostudio.payment.provider.crypto.CryptoService;
import com.safostudio.payment.provider.service.MockWebhookGateway;
import com.safostudio.payment.refund.repository.RefundExecutionRepository;
import com.safostudio.payment.refund.service.RefundExecutionService;
import com.safostudio.payment.routing.repository.RoutingReadRepository.Reason;
import com.safostudio.payment.routing.repository.RoutingRevisionRepository.Edit;
import com.safostudio.payment.routing.service.RoutingService;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.worker.repository.WorkerClaims;
import com.safostudio.payment.worker.service.ExecutionRunner;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Separate executable JVM -> real HTTP adapter + signed HTTP callback -> fenced SQL/ledger. */
class MockProviderHubIT extends RefundFixture {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
  private static final String API_KEY = "isolated-http-demo-api-key-123456";
  private static final String SIGNING = "isolated-http-demo-webhook-secret-12345678901234567890";
  private static Process child;
  private static int port;
  private static Path storage;
  private static Path output;
  private static String origin;
  @Autowired CryptoService crypto;
  @Autowired MockWebhookGateway gateway;
  @Autowired RefundExecutionService refundService;
  @Autowired RefundExecutionRepository refundStore;
  @Autowired ApiKeys keys;
  @Autowired ApiKeyAuthentication keyAuthentication;
  @Autowired MerchantCommands merchantCommands;
  @Autowired RoutingService routing;
  HttpServer receiver;
  ExecutorService callbackThreads;
  WorkerClaims queue;
  ExecutionContext intake;
  Map<UUID, String> trusted = new ConcurrentHashMap<>();
  String currentProvider;
  UUID operation;

  @DynamicPropertySource
  static void simulator(DynamicPropertyRegistry properties) throws Exception {
    try (var socket = new ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress())) {
      port = socket.getLocalPort();
    }
    var directory = Path.of("target", "mock-provider-http-" + UUID.randomUUID()).toAbsolutePath();
    Files.createDirectories(directory);
    storage = directory.resolve("state.json");
    output = directory.resolve("simulator.log");
    origin = "http://127.0.0.1:" + port;
    start();
    properties.add("payment.mock-providers.base-url", () -> origin);
  }

  private static void start() throws Exception {
    start(900_000);
  }

  private static void start(long checkoutTtlMs) throws Exception {
    var jar =
        Path.of("..", "mock-providers", "target", "mock-providers-0.0.1-SNAPSHOT.jar")
            .toAbsolutePath()
            .normalize();
    assertTrue(
        Files.isRegularFile(jar),
        "Build the simulator first: npm run test:tenancy does this automatically");
    String java =
        Path.of(
                System.getProperty("java.home"),
                "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java")
            .toString();
    child =
        new ProcessBuilder(
                java,
                "-jar",
                jar.toString(),
                "--server.port=" + port,
                "--mock-psp.data-file=" + storage,
                "--mock-psp.public-url=" + origin,
                "--mock-psp.checkout-ttl-ms=" + checkoutTtlMs,
                "--mock-psp.lost-response-delay-ms=3000",
                "--logging.level.root=WARN")
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(output.toFile()))
            .start();
    try {
      await(
          () -> {
            try {
              return child.isAlive()
                  && HTTP.send(
                              HttpRequest.newBuilder(URI.create(origin + "/health"))
                                  .timeout(Duration.ofSeconds(1))
                                  .GET()
                                  .build(),
                              HttpResponse.BodyHandlers.discarding())
                          .statusCode()
                      == 200;
            } catch (Exception notReady) {
              return false;
            }
          },
          30,
          "Simulator JVM did not become healthy; see " + output);
    } catch (Throwable failed) {
      child.destroyForcibly();
      throw failed;
    }
  }

  @AfterAll
  static void stop() throws Exception {
    if (child != null) {
      child.destroy();
      if (!child.waitFor(5, TimeUnit.SECONDS)) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
    }
  }

  @BeforeEach
  void connect() throws Exception {
    UUID intakeGrant = UUID.randomUUID();
    UUID intakeService = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO"
                + " service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at)"
                + " VALUES(?,'PLATFORM',?,?,'SANDBOX',?,ARRAY['platform:provider_event:ingest','platform:provider_event:process'],clock_timestamp()+interval"
                + " '1 hour')",
            intakeGrant,
            entity,
            entity,
            intakeService);
    intake =
        new ExecutionContext(
            ExecutionContext.Scope.PLATFORM,
            ExecutionContext.Actor.SERVICE,
            intakeService,
            null,
            0,
            null,
            entity,
            ExecutionContext.Environment.SANDBOX,
            java.util.Set.of("platform:provider_event:ingest", "platform:provider_event:process"),
            0,
            "external-mock-http",
            null,
            intakeGrant,
            null,
            null,
            null);
    queue = new WorkerClaims(new DriverManagerDataSource(database, "app_worker", runtimePassword));
    receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    callbackThreads = Executors.newVirtualThreadPerTaskExecutor();
    receiver.setExecutor(callbackThreads);
    receiver.createContext(
        "/hook/",
        exchange -> {
          int response = 500;
          try {
            UUID account =
                UUID.fromString(exchange.getRequestURI().getPath().substring("/hook/".length()));
            String selected = trusted.get(account);
            if (selected == null) response = 404;
            else {
              var headers =
                  new HashMap<String, java.util.List<String>>(exchange.getRequestHeaders());
              ExecutionContexts.call(
                  intake,
                  () -> {
                    try {
                      return gateway.receive(account, selected, exchange.getRequestBody(), headers);
                    } catch (java.io.IOException failure) {
                      throw new java.io.UncheckedIOException(failure);
                    }
                  });
              response = 202;
            }
          } catch (MockWebhookGateway.RetryRequired busy) {
            response = 503;
          } catch (AccessDeniedException invalid) {
            response = 401;
          } catch (Exception failure) {
            response = 500;
          } finally {
            exchange.sendResponseHeaders(response, -1);
            exchange.close();
          }
        });
    receiver.start();
  }

  @AfterEach
  void disconnect() {
    if (receiver != null) receiver.stop(0);
    if (callbackThreads != null) callbackThreads.close();
  }

  @Test
  void allFourSeparateProvidersCompleteRealHubPaymentsAndTenTwentySeventyRefunds()
      throws Exception {
    for (var profile :
        new String[][] {
          {"atlas-card", "CARD", "11"},
          {"river-bank", "BANK_TRANSFER", "12"},
          {"orbit-wallet", "WALLET", "13"},
          {"summit-pay", "CARD", "14"}
        }) {
      configure(profile[0], profile[1], profile[2], "SUCCESS");
      create(profile[1], 5000);
      finishPayment();
      var funding = event(payment, "PAYMENT_FUNDING_CONFIRMED", "PAYMENT", 100);
      ExecutionContexts.call(executor, () -> postings.funding(funding, usd("0")));
      for (String amount : new String[] {"10", "20", "70"}) {
        var refund = request("http-refund-" + amount + "-" + root, amount);
        approve(refund);
        var refundOperation =
            ExecutionContexts.call(
                executor,
                () ->
                    refundService.execute(
                        refund,
                        Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS),
                        5000));
        var runner = new ExecutionRunner(refundStore, tx, provider);
        for (int step = 0; step < 15; step++) {
          due(refundOperation);
          runner.run(claim(refundOperation));
          if (rows().stream()
              .filter(r -> r.id().equals(refund))
              .allMatch(r -> r.accountingStatus().equals("POSTED"))) break;
          Thread.sleep(150);
        }
        assertTrue(
            rows().stream()
                .filter(r -> r.id().equals(refund))
                .allMatch(
                    r -> r.status().equals("SUCCEEDED") && r.accountingStatus().equals("POSTED")));
      }
      amounts("100", "0", "0");
      assertEquals(4, remote("GET", "/operations", null).size());
      assertEquals(
          3L,
          ownerJdbc()
              .queryForObject(
                  "SELECT count(*) FROM ledger_journals WHERE payment_id=? AND effect='DISBURSE'",
                  Long.class,
                  payment));
      await(
          () ->
              ownerJdbc()
                      .queryForObject(
                          "SELECT count(*) FROM provider_event_inbox WHERE provider_account_id=?",
                          Integer.class,
                          root)
                  >= 4,
          12,
          "Signed callbacks did not reach the durable hub inbox");
    }
  }

  @Test
  void hostedCheckoutAndLongPendingCompleteThroughCallbacksAndQueries() throws Exception {
    configure("orbit-wallet", "WALLET", "13", "CUSTOMER_ACTION");
    create("WALLET", 5000);
    runPayment();
    assertEquals("CUSTOMER_ACTION", status());
    var listed = remote("GET", "/operations", null);
    String url =
        ExecutionContexts.call(
            tenant, () -> payments.status(payment).orElseThrow().customerActionUrl());
    assertEquals(listed.get(0).path("actionUrl").asString(), url);
    assertTrue(url.startsWith(origin + "/checkout/"));
    var completed =
        HTTP.send(
            HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("success=true"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, completed.statusCode());
    finishPayment();
    assertEquals("SUCCEEDED", status());
    assertEquals(
        null,
        ExecutionContexts.call(
            tenant, () -> payments.status(payment).orElseThrow().customerActionUrl()));
    configure("river-bank", "BANK_TRANSFER", "12", "PENDING_MANUAL");
    create("BANK_TRANSFER", 5000);
    runPayment();
    Thread.sleep(2300);
    runPayment();
    assertEquals("PENDING", status());
    String key = remote("GET", "/operations", null).get(0).path("operationId").asString();
    remote("POST", "/operations/" + key + "/complete?success=true", Map.of());
    finishPayment();
    assertEquals("SUCCEEDED", status());
  }

  @Test
  void expiredHostedCheckoutClearsThePaymentActionLinkWithoutCapturing() throws Exception {
    stop();
    try {
      start(8_000);
      configure("orbit-wallet", "WALLET", "13", "CUSTOMER_ACTION");
      create("WALLET", 5000);
      runPayment();
      assertEquals("CUSTOMER_ACTION", status());
      var url =
          ExecutionContexts.call(
              tenant, () -> payments.status(payment).orElseThrow().customerActionUrl());
      assertNotNull(url);
      await(
          () ->
              ownerJdbc()
                      .queryForObject(
                          """
                          SELECT count(*) FROM provider_event_inbox
                          WHERE provider_account_id=?
                            AND diagnostic_code='MOCK_CHECKOUT_EXPIRED' AND status='ROUTED'
                          """,
                          Integer.class,
                          root)
                  == 1,
          15,
          "Checkout expiry callback did not schedule a query");
      runPayment();
      assertEquals("FAILED", status());
      assertNull(
          ExecutionContexts.call(
              tenant, () -> payments.status(payment).orElseThrow().customerActionUrl()));
      assertEquals(
          404,
          HTTP.send(
                  HttpRequest.newBuilder(URI.create(url)).GET().build(),
                  HttpResponse.BodyHandlers.discarding())
              .statusCode());
      assertEquals(
          0L,
          ownerJdbc()
              .queryForObject(
                  "SELECT count(*) FROM ledger_journals WHERE payment_id=? AND effect='CAPTURE'",
                  Long.class,
                  payment));
    } finally {
      stop();
      start();
    }
  }

  @Test
  void duplicateAndOutOfOrderCallbacksAndStaleStatusNeverDuplicateCapture() throws Exception {
    for (String scenario :
        new String[] {
          "DUPLICATE_CALLBACK", "DUPLICATE_CALLBACK_NEW_EVENT_ID", "OUT_OF_ORDER", "STATUS_LAG"
        }) {
      configure("atlas-card", "CARD", "11", scenario);
      create("CARD", 5000);
      finishPayment();
      if (scenario.equals("DUPLICATE_CALLBACK"))
        await(
            () ->
                ownerJdbc()
                        .queryForObject(
                            "SELECT COALESCE(max(delivery_count),0) FROM provider_event_inbox WHERE"
                                + " provider_account_id=?",
                            Long.class,
                            root)
                    >= 2,
            12,
            "Duplicate callback missing");
      if (scenario.equals("DUPLICATE_CALLBACK_NEW_EVENT_ID"))
        await(
            () ->
                ownerJdbc()
                        .queryForObject(
                            """
                            SELECT count(DISTINCT provider_event_id) FROM provider_event_inbox
                            WHERE provider_account_id=? AND status='ROUTED'
                              AND outcome='CONFIRMED_SUCCESS'
                            """,
                            Integer.class,
                            root)
                    == 2,
            12,
            "Both distinct callbacks for the same successful operation must be routed");
      if (scenario.equals("OUT_OF_ORDER"))
        await(
            () ->
                ownerJdbc()
                        .queryForObject(
                            "SELECT count(*) FROM provider_event_inbox WHERE provider_account_id=?",
                            Integer.class,
                            root)
                    >= 2,
            12,
            "Out-of-order callback missing");
      assertEquals("SUCCEEDED", status());
      assertEquals(
          1L,
          ownerJdbc()
              .queryForObject(
                  "SELECT count(*) FROM ledger_journals WHERE payment_id=? AND effect='CAPTURE'",
                  Long.class,
                  payment));
      assertEquals(1, remote("GET", "/operations", null).size());
    }
  }

  @Test
  void simulatePublishAndRollbackRoutingOnHistoricalSales() throws Exception {
    var merchant = provisionMerchantRouting();
    configure("atlas-card", "CARD", "11", "SUCCESS");
    UUID firstBinding = binding;
    UUID first = route(10);
    configure("summit-pay", "CARD", "14", "SUCCESS");
    UUID secondBinding = binding;
    UUID second = route(20);
    startRoutedPayment(merchant);
    var edits = List.of(new Edit(second, 1, true));
    UUID draft = ExecutionContexts.call(tenant, () -> routing.saveDraft(edits));
    UUID stale = ExecutionContexts.call(tenant, () -> routing.saveDraft(edits));
    var sim = ExecutionContexts.call(tenant, () -> routing.simulate(draft, 10));
    assertEquals(1, sim.sampled());
    assertEquals(1, sim.changed());
    assertEquals(0, sim.lostRoute());
    assertEquals("PRIORITY_CHANGED", sim.payments().getFirst().reason());
    assertEquals(firstBinding, sim.payments().getFirst().beforeBinding());
    assertEquals(secondBinding, sim.payments().getFirst().afterBinding());
    assertEquals(first.toString(), JSON.readTree(routingSnapshot()).path("ruleId").asString());
    assertEquals(draft, ExecutionContexts.call(tenant, () -> routing.applyRevision(draft, false)));
    assertThrows(
        BusinessException.class,
        () -> ExecutionContexts.call(tenant, () -> routing.applyRevision(stale, false)));
    UUID routed =
        ExecutionContexts.call(
            merchant,
            () ->
                merchantCommands.create(
                    usd("100"), "CARD", "after-publish", "after-publish", null));
    var route = ExecutionContexts.call(tenant, () -> routing.paymentRouting(routed));
    assertEquals(draft.toString(), route.configurationVersion());
    assertEquals(secondBinding, route.primary().bindingId());
    UUID rollback = ExecutionContexts.call(tenant, () -> routing.applyRevision(draft, true));
    assertNotEquals(draft, rollback);
    assertEquals(
        firstBinding,
        ExecutionContexts.call(
                tenant, () -> routing.preview("CARD", "USD", java.math.BigDecimal.TEN))
            .bindingId());
    UUID disabled =
        ExecutionContexts.call(
            tenant,
            () ->
                routing.saveDraft(
                    List.of(new Edit(first, 10, false), new Edit(second, 20, false))));
    var loss = ExecutionContexts.call(tenant, () -> routing.simulate(disabled, 1));
    assertEquals(1, loss.lostRoute());
    assertEquals(1, loss.withoutRoute());
    assertEquals("NO_ELIGIBLE_RULE", loss.payments().getFirst().reason());
    assertNull(loss.payments().getFirst().afterBinding());
    var history = ExecutionContexts.call(tenant, routing::history);
    assertTrue(history.stream().anyMatch(r -> r.id().equals(rollback) && r.active()));
    assertEquals(
        draft.toString(),
        ExecutionContexts.call(tenant, () -> routing.paymentRouting(routed))
            .configurationVersion());
    var foreign =
        tenant(alice, otherOrg, OrganizationRole.OWNER, ExecutionContext.Environment.SANDBOX);
    assertTrue(ExecutionContexts.call(foreign, routing::history).isEmpty());
    assertThrows(
        BusinessException.class,
        () -> ExecutionContexts.call(foreign, () -> routing.simulate(draft, 10)));
  }

  @Test
  void lostResponseWorkerTakeoverAndRedeliveryProduceOneCapture() throws Exception {
    configure("atlas-card", "CARD", "11", "TIMEOUT_AFTER_ACCEPT");
    create("CARD", 1000);
    String classpath =
        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    var args = Files.createTempFile(storage.getParent(), "worker-", ".args");
    Files.writeString(args, "-cp\n\"" + classpath.replace('\\', '/') + "\"\n");
    var workerLog = args.resolveSibling(args.getFileName() + ".log");
    var worker =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + args,
                InterruptedPaymentWorker.class.getName(),
                origin,
                service.toString(),
                operation.toString())
            .redirectErrorStream(true)
            .redirectOutput(workerLog.toFile())
            .start();
    try {
      assertTrue(worker.waitFor(60, TimeUnit.SECONDS), "Worker failed to finish: " + workerLog);
      assertEquals(
          InterruptedPaymentWorker.LOST_RESULT_EXIT, worker.exitValue(), "See " + workerLog);
    } finally {
      if (worker.isAlive()) worker.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
    }
    ownerJdbc()
        .update(
            "UPDATE worker_tasks SET lease_until=clock_timestamp()-interval '1 second' WHERE aggregate_id=? AND status='LEASED'",
            operation);
    var accepted = remote("GET", "/operations", null);
    assertEquals(1, accepted.size());
    assertEquals("CONFIRMED_SUCCESS", accepted.get(0).path("outcome").asString());
    var deliveries = remote("GET", "/deliveries", null);
    assertEquals(1, deliveries.size());
    remote(
        "POST", "/deliveries/" + deliveries.get(0).path("id").asString() + "/redeliver", Map.of());
    finishPayment();
    await(
        () ->
            ownerJdbc()
                    .queryForObject(
                        "SELECT COALESCE(max(delivery_count),0) FROM provider_event_inbox WHERE provider_account_id=?",
                        Long.class,
                        root)
                >= 2,
        12,
        "Expected duplicate signed event");
    assertEquals("SUCCEEDED", status());
    assertEquals(1, remote("GET", "/operations", null).size());
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT submission_count FROM provider_attempts WHERE operation_id=?",
                Integer.class,
                operation));
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM ledger_journals WHERE payment_id=? AND effect='CAPTURE'",
                Integer.class,
                payment));
  }

  @Test
  void genuineNetworkTimeoutAfterRemoteAcceptanceAndLostCallbacksRecoverWithoutResubmit()
      throws Exception {
    configure("atlas-card", "CARD", "11", "TIMEOUT_AFTER_ACCEPT");
    create("CARD", 1000);
    runPayment();
    assertEquals("UNKNOWN", status());
    finishPayment();
    assertEquals(1, remote("GET", "/operations", null).size());
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT submission_count FROM provider_attempts WHERE operation_id=?",
                Integer.class,
                operation));
    configure("summit-pay", "CARD", "14", "LOST_CALLBACK");
    create("CARD", 5000);
    finishPayment();
    assertEquals(0, remote("GET", "/deliveries", null).size());
    assertEquals("SUCCEEDED", status());
  }

  @Test
  void simulatorKilledAfterAcceptanceRecoversItsSameOperationAndCallbackQueueFromOwnStorage()
      throws Exception {
    configure("river-bank", "BANK_TRANSFER", "12", "PENDING_MANUAL");
    create("BANK_TRANSFER", 5000);
    runPayment();
    var before = remote("GET", "/operations", null).get(0);
    String key = before.path("operationId").asString();
    child.destroyForcibly();
    assertTrue(child.waitFor(10, TimeUnit.SECONDS));
    start();
    var recovered = remote("GET", "/operations/" + key, null);
    assertEquals(before.path("reference").asString(), recovered.path("reference").asString());
    remote("POST", "/operations/" + key + "/complete?success=true", Map.of());
    finishPayment();
    assertEquals("SUCCEEDED", status());
    assertEquals(1, remote("GET", "/operations", null).size());
  }

  @Test
  void fencedNonExecutionUsesFrozenFallbackOnceAndReplaysTheOriginalPayment() throws Exception {
    var fixtureAccount = root;
    var merchant = provisionMerchantRouting();
    configure("atlas-card", "CARD", "11", "FENCED_NON_EXECUTION");
    var primaryAccount = root;
    var primaryRule = route(10);
    configure("summit-pay", "CARD", "14", "SUCCESS");
    var fallbackAccount = root;
    var fallbackRule = route(20);
    startRoutedPayment(merchant);
    String snapshot = routingSnapshot();
    assertEquals(primaryRule.toString(), JSON.readTree(snapshot).path("ruleId").asString());
    assertEquals(
        fallbackRule.toString(),
        JSON.readTree(snapshot).path("fallback").path("ruleId").asString());
    assertEquals(
        Reason.PRIORITY_RULE,
        ExecutionContexts.call(tenant, () -> routing.paymentRouting(payment)).reason());

    runPayment();
    assertEquals("UNKNOWN", status());
    assertEquals(1, attemptCount());
    var firstKey = attemptKey(1);
    assertEquals(0, remote("GET", "/operations", null).size());

    // A newer, higher priority alternative cannot replace the original fallback.
    configure("summit-pay", "CARD", "14", "SUCCESS");
    route(15);
    runPayment();
    assertEquals(2, attemptCount());
    assertEquals(firstKey, attemptKey(1));
    assertNotEquals(firstKey, attemptKey(2));
    assertEquals(
        "NOT_EXECUTED",
        ownerJdbc()
            .queryForObject(
                """
                SELECT e.outcome FROM provider_attempt_observations e
                JOIN provider_attempts a ON a.id=e.attempt_id
                WHERE a.operation_id=? AND a.attempt_number=1
                  AND a.provider_account_id=? AND a.dispatch_action='QUERY'
                  AND a.submission_count=1 AND e.accepted AND e.error_code='MOCK_KEY_FENCED'
                """,
                String.class,
                operation,
                primaryAccount));

    finishPayment();
    assertEquals("SUCCEEDED", status());
    assertEquals(0, remote("GET", "/operations", null).size());
    assertEquals(
        "NOT_EXECUTED",
        remote("GET", "/operations/" + firstKey, null, "atlas-card", primaryAccount)
            .path("outcome")
            .asString());
    var fallbackOperations = remote("GET", "/operations", null, "summit-pay", fallbackAccount);
    assertEquals(1, fallbackOperations.size());
    assertEquals("CONFIRMED_SUCCESS", fallbackOperations.get(0).path("outcome").asString());
    assertEquals(
        fallbackAccount,
        ownerJdbc()
            .queryForObject(
                "SELECT provider_account_id FROM payments WHERE id=?", UUID.class, payment));
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM ledger_journals WHERE payment_id=? AND effect='CAPTURE'",
                Integer.class,
                payment));
    assertEquals(payment, submitRoutedPayment(merchant, "first-key"));
    assertEquals(payment, submitRoutedPayment(merchant, "alias-key"));
    assertEquals(snapshot, routingSnapshot());
    assertEquals(2, attemptCount());
    var explanation = ExecutionContexts.call(tenant, () -> routing.paymentRouting(payment));
    assertEquals(Reason.PRIMARY_NOT_EXECUTED, explanation.reason());
    assertEquals(primaryRule, explanation.primary().ruleId());
    assertEquals(fallbackRule, explanation.fallback().ruleId());
    assertEquals(explanation.fallback().bindingId(), explanation.activeBindingId());
    var otherTenant =
        tenant(alice, otherOrg, OrganizationRole.OWNER, ExecutionContext.Environment.SANDBOX);
    assertNull(ExecutionContexts.call(otherTenant, () -> routing.paymentRouting(payment)));

    // Refund preparation must inherit the winning SALE binding and account.
    var funding = event(payment, "PAYMENT_FUNDING_CONFIRMED", "PAYMENT", 100);
    ExecutionContexts.call(executor, () -> postings.funding(funding, usd("0")));
    var refund = request("failover-refund", "10");
    approve(refund);
    UUID refundOperation =
        ExecutionContexts.call(
            executor,
            () ->
                refundService.execute(
                    refund,
                    Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS),
                    5000));
    assertEquals(
        JSON.readTree(snapshot).path("fallback").path("bindingId").asString(),
        ownerJdbc()
            .queryForObject(
                "SELECT binding_snapshot->>'bindingId' FROM refund_operations WHERE id=?",
                String.class,
                refundOperation));
    new ExecutionRunner(refundStore, tx, provider).run(claim(refundOperation));
    assertEquals(
        "SUCCEEDED",
        ownerJdbc()
            .queryForObject(
                "SELECT final_outcome FROM refund_operations WHERE id=?",
                String.class,
                refundOperation));

    var metrics =
        ExecutionContexts.call(tenant, routing::metrics).stream()
            .filter(row -> !row.accountId().equals(fixtureAccount))
            .toList();
    assertEquals(3, metrics.size());
    var rejected =
        metrics.stream()
            .filter(row -> row.accountId().equals(primaryAccount))
            .findFirst()
            .orElseThrow();
    assertEquals(1, rejected.submissions());
    assertEquals(1, rejected.technicalErrors());
    assertEquals(0, rejected.approvals() + rejected.declines());
    assertTrue(rejected.p95Millis() >= 0);
    var fallbackMetrics =
        metrics.stream().filter(m -> m.accountId().equals(fallbackAccount)).toList();
    assertEquals(
        List.of("REFUND", "SALE"), fallbackMetrics.stream().map(m -> m.operationKind()).toList());
    for (var row : fallbackMetrics) {
      assertEquals(1, row.submissions());
      assertEquals(1, row.approvals());
      assertEquals(0, row.technicalErrors());
    }
    assertTrue(ExecutionContexts.call(otherTenant, routing::metrics).isEmpty());
  }

  @Test
  void recoveryAfterAcceptanceQueriesThePrimaryKeyAndNeverUsesFallback() throws Exception {
    var merchant = provisionMerchantRouting();
    configure("atlas-card", "CARD", "11", "LOST_CALLBACK");
    var primaryAccount = root;
    route(10);
    configure("summit-pay", "CARD", "14", "SUCCESS");
    route(20);
    startRoutedPayment(merchant);
    var firstKey = attemptKey(1);
    interruptRunnerAt(ExecutionRunner.Boundary.AFTER_PROVIDER);
    assertEquals(1, attemptCount());
    assertEquals(0, remote("GET", "/operations", null).size());
    finishPayment();
    assertEquals(firstKey, attemptKey(1));
    assertEquals(1, attemptCount());
    assertEquals(
        primaryAccount,
        ownerJdbc()
            .queryForObject(
                "SELECT provider_account_id FROM payments WHERE id=?", UUID.class, payment));
    assertEquals(
        "QUERY",
        ownerJdbc()
            .queryForObject(
                "SELECT dispatch_action FROM provider_attempts WHERE operation_id=?",
                String.class,
                operation));
    var metrics = ExecutionContexts.call(tenant, routing::metrics).getFirst();
    assertEquals(1, metrics.approvals());
    assertEquals(0, metrics.submissions());
    assertNull(metrics.p50Millis());
    assertNull(metrics.p95Millis());
  }

  @Test
  void missingRemoteKeyRemainsUnknownAndCannotUseFallback() throws Exception {
    var merchant = provisionMerchantRouting();
    configure("atlas-card", "CARD", "11", "SUCCESS");
    route(10);
    configure("summit-pay", "CARD", "14", "SUCCESS");
    route(20);
    startRoutedPayment(merchant);
    var firstKey = attemptKey(1);
    interruptRunnerAt(ExecutionRunner.Boundary.AFTER_PREPARE);
    runPayment();
    runPayment();
    assertEquals("UNKNOWN", status());
    assertEquals(firstKey, attemptKey(1));
    assertEquals(1, attemptCount());
    assertEquals(0, remote("GET", "/operations", null).size());
  }

  @Test
  void businessDeclineCannotUseAnAvailableFallback() throws Exception {
    var merchant = provisionMerchantRouting();
    configure("atlas-card", "CARD", "11", "DECLINE");
    route(10);
    configure("summit-pay", "CARD", "14", "SUCCESS");
    route(20);
    startRoutedPayment(merchant);
    runPayment();
    assertEquals("FAILED", status());
    assertEquals(1, attemptCount());
    assertEquals(0, remote("GET", "/operations", null).size());
  }

  @Test
  void disabledFallbackDoesNotMoveToTheNextRule() throws Exception {
    var merchant = provisionMerchantRouting();
    configure("atlas-card", "CARD", "11", "FENCED_NON_EXECUTION");
    route(10);
    configure("summit-pay", "CARD", "14", "SUCCESS");
    route(20);
    var fallbackBinding = binding;
    configure("summit-pay", "CARD", "14", "SUCCESS");
    route(30);
    startRoutedPayment(merchant);
    runPayment();
    ownerJdbc()
        .update(
            "UPDATE merchant_provider_accounts SET sales_enabled=false WHERE id=?",
            fallbackBinding);
    runPayment();
    assertEquals("FAILED", status());
    assertEquals(1, attemptCount());
    assertEquals(0, remote("GET", "/operations", null).size());
  }

  private ExecutionContext provisionMerchantRouting() {
    ownerJdbc()
        .update(
            "INSERT INTO merchant_execution_policies VALUES(?,'SANDBOX',?,?)", org, entity, grant);
    var key =
        ExecutionContexts.call(
            tenant,
            () ->
                keys.issue(
                    "Failover test",
                    List.of("org:payment:create", "org:payment:read"),
                    Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS)));
    return keyAuthentication.authenticate(key.secret(), "sandbox-sale-failover");
  }

  private UUID route(int priority) {
    var rule = UUID.randomUUID();
    ownerJdbc()
        .update(
            """
            INSERT INTO routing_rules(id,organization_id,environment,merchant_provider_account_id,method,currency,priority,enabled)
            VALUES(?,?,'SANDBOX',?,'CARD','USD',?,true)
            """,
            rule,
            org,
            binding,
            priority);
    return rule;
  }

  private void startRoutedPayment(ExecutionContext merchant) {
    payment = submitRoutedPayment(merchant, "first-key");
    operation =
        ExecutionContexts.call(tenant, () -> payments.status(payment).orElseThrow().operationId());
  }

  private void interruptRunnerAt(ExecutionRunner.Boundary stopAt) throws Exception {
    var lease = claim(operation);
    var interrupted = new IllegalStateException("Simulated worker interruption");
    var runner =
        new ExecutionRunner(
            executions,
            tx,
            provider,
            boundary -> {
              if (boundary == stopAt) throw interrupted;
            });
    assertEquals(interrupted, assertThrows(IllegalStateException.class, () -> runner.run(lease)));
    ownerJdbc()
        .update(
            "UPDATE worker_tasks SET lease_until=clock_timestamp()-interval '1 second' WHERE id=?",
            lease.taskId());
  }

  private UUID submitRoutedPayment(ExecutionContext merchant, String key) {
    return ExecutionContexts.call(
        merchant, () -> merchantCommands.create(usd("100"), "CARD", "routed-sale", key, null));
  }

  private int attemptCount() {
    return ownerJdbc()
        .queryForObject(
            "SELECT count(*) FROM provider_attempts WHERE operation_id=?",
            Integer.class,
            operation);
  }

  private UUID attemptKey(int number) {
    return ownerJdbc()
        .queryForObject(
            "SELECT provider_operation_id FROM provider_attempts WHERE operation_id=? AND"
                + " attempt_number=?",
            UUID.class,
            operation,
            number);
  }

  private String routingSnapshot() {
    return ownerJdbc()
        .queryForObject(
            "SELECT routing_snapshot::text FROM payment_operations WHERE id=?",
            String.class,
            operation);
  }

  @Test
  void rateLimitAndFinalDeclineDoNotCreateCapturesOrPretendSuccess() throws Exception {
    for (String scenario : new String[] {"RATE_LIMIT", "DECLINE"}) {
      configure("atlas-card", "CARD", "11", scenario);
      create("CARD", 5000);
      runPayment();
      if (scenario.equals("RATE_LIMIT")) {
        assertEquals("PENDING", status());
        for (int i = 0; i < 5 && !status().equals("FAILED"); i++) {
          ownerJdbc()
              .update(
                  "UPDATE provider_execution_circuits SET open_until=clock_timestamp()-interval '1"
                      + " second' WHERE provider_account_id=? AND open_until IS NOT NULL",
                  root);
          runPayment();
        }
      }
      assertEquals("FAILED", status());
      assertEquals(
          0L,
          ownerJdbc()
              .queryForObject(
                  "SELECT count(*) FROM ledger_journals WHERE payment_id=? AND effect='CAPTURE'",
                  Long.class,
                  payment));
      assertEquals(
          scenario.equals("RATE_LIMIT") ? 0 : 1, remote("GET", "/operations", null).size());
    }
  }

  private void configure(String profile, String method, String suffix, String scenario)
      throws Exception {
    currentProvider = profile;
    root = UUID.randomUUID();
    binding = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO"
                + " provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region,status,sales_enabled,refunds_enabled)"
                + " VALUES(?,?,'SANDBOX',?::uuid,true,'LOCAL','ACTIVE',true,true)",
            root,
            entity,
            "10000000-0000-0000-0000-0000000000" + suffix);
    ownerJdbc()
        .update(
            "INSERT INTO"
                + " merchant_provider_accounts(id,organization_id,environment,platform_entity_id,provider_account_id,verification_status,sales_enabled,refunds_enabled)"
                + " VALUES(?,?,'SANDBOX',?,?,'VERIFIED',true,true)",
            binding,
            org,
            entity,
            root);
    ownerJdbc()
        .update(
            "INSERT INTO provider_account_capabilities"
                + " VALUES(?,'SANDBOX',?,?,'USD',true,true,true,0.01,1000000)",
            entity,
            root,
            method);
    ownerJdbc()
        .update(
            "INSERT INTO merchant_provider_capabilities"
                + " VALUES(?,'SANDBOX',?,?,'USD',true,true,true)",
            org,
            binding,
            method);
    for (var secret :
        Map.of("api_key", API_KEY, "webhook_secret", SIGNING, "mock_scenario", scenario)
            .entrySet()) {
      var encrypted =
          crypto.encrypt(secret.getValue(), entity + "/SANDBOX/" + root + "/" + secret.getKey());
      ownerJdbc()
          .update(
              "INSERT INTO"
                  + " provider_credentials(platform_entity_id,environment,provider_account_id,credential_key,ciphertext,key_version)"
                  + " VALUES(?,'SANDBOX',?,?,?,?)",
              entity,
              root,
              secret.getKey(),
              encrypted.ciphertext(),
              encrypted.keyVersion());
    }
    trusted.put(root, profile);
    var body =
        Map.of(
            "accountId",
            root,
            "apiKey",
            API_KEY,
            "webhookSecret",
            SIGNING,
            "webhookUrl",
            "http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook/" + root);
    var result =
        HTTP.send(
            HttpRequest.newBuilder(URI.create(origin + "/admin/" + profile + "/accounts"))
                .header("Content-Type", "application/json")
                .header("X-Mock-Admin-Key", "demo-admin-local-only")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, result.statusCode());
  }

  private void create(String method, int timeout) {
    payment =
        ExecutionContexts.call(
            tenant,
            () ->
                payments.create(
                    new PaymentCommand(
                        binding,
                        usd("100"),
                        method,
                        UUID.randomUUID().toString(),
                        UUID.randomUUID().toString(),
                        Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS),
                        timeout),
                    grant));
    operation =
        ExecutionContexts.call(tenant, () -> payments.status(payment).orElseThrow().operationId());
  }

  private void runPayment() throws Exception {
    due(operation);
    new ExecutionRunner(executions, tx, provider).run(claim(operation));
  }

  private void finishPayment() throws Exception {
    for (int i = 0; i < 35; i++) {
      var facts = ExecutionContexts.call(tenant, () -> payments.status(payment).orElseThrow());
      if (facts.accountingStatus().equals("POSTED")) return;
      runPayment();
      Thread.sleep(150);
    }
    throw new AssertionError("HTTP payment did not post; state=" + status());
  }

  private String status() {
    return ExecutionContexts.call(tenant, () -> payments.status(payment).orElseThrow().state());
  }

  private void due(UUID aggregate) {
    ownerJdbc()
        .update(
            "UPDATE worker_tasks SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE"
                + " aggregate_id=? AND status='PENDING'",
            aggregate);
  }

  private com.safostudio.payment.worker.domain.WorkerLease claim(UUID aggregate) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      due(aggregate);
      var candidate = queue.claim(service, "SAGA", 60);
      if (candidate.isPresent()) {
        assertEquals(aggregate, candidate.get().aggregateId());
        return candidate.get();
      }
      // The callback router may briefly own this row. An empty SKIP LOCKED claim is normal.
      Thread.sleep(20);
    }
    throw new AssertionError("Execution task remained unavailable during HTTP callback routing");
  }

  private JsonNode remote(String method, String path, Object body) throws Exception {
    return remote(method, path, body, currentProvider, root);
  }

  private JsonNode remote(String method, String path, Object body, String profile, UUID account)
      throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create(origin + "/v1/" + profile + path))
            .timeout(Duration.ofSeconds(5))
            .header("X-Mock-Account", account.toString())
            .header("X-Mock-Key", API_KEY)
            .header("Content-Type", "application/json");
    if (method.equals("GET")) request.GET();
    else request.POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode());
    return JSON.readTree(response.body());
  }

  private static void await(BooleanSupplier condition, int seconds, String message)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) return;
      Thread.sleep(100);
    }
    throw new AssertionError(message);
  }
}
