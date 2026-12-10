package com.safostudio.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.merchant.service.ApiKeyAuthentication;
import com.safostudio.payment.merchant.service.ApiKeys;
import com.safostudio.payment.merchant.service.MerchantWebhooks;
import com.safostudio.payment.merchant.webhook.WebhookDispatcher;
import com.safostudio.payment.merchant.webhook.WebhookQueue;
import com.safostudio.payment.merchant.webhook.WebhookSignatures;
import com.safostudio.payment.merchant.webhook.WebhookTransport;
import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.provider.crypto.CryptoService;
import com.safostudio.payment.shared.cursor.ScopedCursorCodec;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.worker.service.ExecutionQueue;
import com.safostudio.payment.worker.service.ExecutionRunner;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

/** External merchant HTTP, scoped SQL, real signed HTTP deliveries and crash/retry fencing. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.config.location=classpath:application-access-test.yaml",
      "spring.datasource.hikari.maximum-pool-size=6"
    })
class MerchantWebhookIT extends RefundFixture {
  private static final Receiver RECEIVER = new Receiver();
  private static final int DEMO_PORT = demoPort();

  @DynamicPropertySource
  static void destination(DynamicPropertyRegistry registry) {
    registry.add(
        "payment.merchant.webhooks.sandbox-loopback-origins",
        () -> RECEIVER.origin() + ",http://127.0.0.1:" + DEMO_PORT);
  }

  @AfterAll
  static void stop() {
    RECEIVER.server.stop(0);
  }

  @Autowired MerchantWebhooks webhooks;
  @Autowired ApiKeys keys;
  @Autowired ApiKeyAuthentication authentication;
  @Autowired WebhookTransport transport;
  @Autowired CryptoService crypto;

  @Value("${local.server.port}")
  int port;

  UUID webhookService, webhookGrant;
  WebhookQueue queue;
  WebhookDispatcher dispatcher;

  @BeforeEach
  void webhookWorker() {
    RECEIVER.received.clear();
    RECEIVER.businessEvents.clear();
    RECEIVER.status.clear();
    webhookService = UUID.randomUUID();
    webhookGrant = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO service_grants(id,scope_kind,scope_id,organization_id,environment,service_id,permissions,expires_at) VALUES(?,'ORGANIZATION',?,?,'SANDBOX',?,ARRAY['org:webhook:deliver'],now()+interval '1 hour')",
            webhookGrant,
            org,
            org,
            webhookService);
    ownerJdbc().update("INSERT INTO worker_assignments VALUES('app_worker',?)", webhookService);
    ownerJdbc()
        .update("INSERT INTO merchant_webhook_workers VALUES(?,'SANDBOX',?)", org, webhookGrant);
    ownerJdbc()
        .update(
            "INSERT INTO merchant_execution_policies VALUES(?,'SANDBOX',?,?)", org, entity, grant);
    queue = new WebhookQueue(new DriverManagerDataSource(database, "app_worker", runtimePassword));
    dispatcher = new WebhookDispatcher(queue, transport, crypto);
  }

  @Test
  void standaloneDemoClientReceivesSignedCallbackAndRestartResumesTheSamePayment()
      throws Exception {
    var endpoint =
        ExecutionContexts.call(
            tenant,
            () ->
                webhooks.create(
                    "http://127.0.0.1:" + DEMO_PORT + "/events", List.of("payment.created")));
    var key =
        ExecutionContexts.call(
            tenant,
            () ->
                keys.issue(
                    "Standalone demo",
                    List.of("org:payment:read", "org:payment:create"),
                    Instant.now().plus(1, ChronoUnit.DAYS)));
    var rootPath = Path.of("..").toAbsolutePath().normalize();
    var output = rootPath.resolve("target/stage11/demo-" + org + ".log");
    Files.createDirectories(output.getParent());
    var paymentQueue =
        new ExecutionQueue(new DriverManagerDataSource(database, "app_worker", runtimePassword));
    var runner = new ExecutionRunner(executions, tx, provider);
    for (int launch = 0; launch < 2; launch++) {
      var builder =
          new ProcessBuilder("node", "tools/demo-merchant.mjs")
              .directory(rootPath.toFile())
              .redirectErrorStream(true)
              .redirectOutput(ProcessBuilder.Redirect.appendTo(output.toFile()));
      var environment = builder.environment();
      environment.keySet().removeIf(name -> name.startsWith("MERCHANT_"));
      environment.put("MERCHANT_API_KEY", key.secret());
      environment.put("MERCHANT_WEBHOOK_SECRET", endpoint.secret());
      environment.put("MERCHANT_ORGANIZATION_ID", org.toString());
      environment.put("MERCHANT_PAYMENT_BINDING_ID", binding.toString());
      environment.put("MERCHANT_API_BASE_URL", "http://127.0.0.1:" + port);
      environment.put("MERCHANT_DEMO_PORT", Integer.toString(DEMO_PORT));
      var process = builder.start();
      try {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (process.isAlive() && System.nanoTime() < deadline) {
          var task = paymentQueue.claim(service, 60);
          if (task.isPresent()) runner.run(task.orElseThrow());
          dispatcher.runOnce(webhookService);
          Thread.sleep(50);
        }
        assertFalse(process.isAlive(), "Standalone merchant demo timed out");
        assertEquals(0, process.exitValue(), Files.readString(output));
      } finally {
        if (process.isAlive()) process.destroyForcibly();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS));
      }
    }
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM merchant_payment_commands WHERE organization_id=?",
                Long.class,
                org));
    assertTrue(Files.readString(output).contains("signed callback verified and deduplicated"));
  }

  private static int demoPort() {
    try (var socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    } catch (java.io.IOException failure) {
      throw new IllegalStateException(failure);
    }
  }

  @Test
  void externalMerchantCreatesPaymentGetsSignedEventAndReplaysWithoutAnotherBusinessOrLedgerEffect()
      throws Exception {
    var endpoint = create("/a");
    var key =
        ExecutionContexts.call(
            tenant,
            () ->
                keys.issue(
                    "Merchant A",
                    List.of("org:payment:read", "org:payment:create"),
                    Instant.now().plus(1, ChronoUnit.DAYS)));
    String body =
        "{\"amount\":\"12.34\",\"currency\":\"USD\",\"method\":\"CARD\",\"merchantReference\":\"external-order\",\"bindingId\":\""
            + binding
            + "\"}";
    var http = HttpClient.newHttpClient();
    var response =
        http.send(
            HttpRequest.newBuilder(URI.create(base() + "/payments"))
                .header("Authorization", "Bearer " + key.secret())
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "external-order-key")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(202, response.statusCode(), response.body());
    var id = UUID.fromString(new ObjectMapper().readTree(response.body()).path("id").asString());
    var paymentQueue =
        new ExecutionQueue(new DriverManagerDataSource(database, "app_worker", runtimePassword));
    var runner = new ExecutionRunner(executions, tx, provider);
    runner.run(paymentQueue.claim(service, 60).orElseThrow());
    runner.run(paymentQueue.claim(service, 60).orElseThrow());
    assertTrue(dispatcher.runOnce(webhookService));
    assertEquals(1, RECEIVER.received.size());
    var first = RECEIVER.received.getFirst();
    assertTrue(
        WebhookSignatures.verify(
            endpoint.secret(),
            Long.parseLong(first.header("Webhook-Timestamp")),
            first.body(),
            first.header("Webhook-Signature"),
            Instant.now()));
    var event = new ObjectMapper().readTree(first.body());
    assertEquals("payment.created", event.path("type").asString());
    assertEquals(id.toString(), event.path("data").path("paymentId").asString());
    assertEquals(org.toString(), event.path("organizationId").asString());
    assertFalse(new String(first.body(), StandardCharsets.UTF_8).contains(root.toString()));
    var history = ExecutionContexts.call(tenant, () -> webhooks.deliveries(null));
    assertEquals(1, history.items().size());
    var delivery = history.items().getFirst();
    assertEquals("SUCCEEDED", delivery.state());
    assertTrue(ExecutionContexts.call(tenant, () -> webhooks.replay(delivery.id())));
    assertTrue(dispatcher.runOnce(webhookService));
    assertEquals(2, RECEIVER.received.size());
    assertEquals(first.header("Webhook-Id"), RECEIVER.received.getLast().header("Webhook-Id"));
    assertEquals(
        new String(first.body(), StandardCharsets.UTF_8),
        new String(RECEIVER.received.getLast().body(), StandardCharsets.UTF_8));
    assertEquals(1, RECEIVER.businessEvents.size());
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM ledger_journals WHERE payment_id=? AND effect='CAPTURE'",
                Long.class,
                id));
    var status =
        http.send(
            HttpRequest.newBuilder(URI.create(base() + "/payments/" + id))
                .header("Authorization", "Bearer " + key.secret())
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, status.statusCode());
    assertTrue(status.body().contains("SUCCEEDED"));
    var other = tenant(alice, otherOrg, OrganizationRole.OWNER, Environment.SANDBOX);
    var otherKey =
        ExecutionContexts.call(
            other,
            () ->
                keys.issue(
                    "Merchant B",
                    List.of("org:payment:read"),
                    Instant.now().plus(1, ChronoUnit.DAYS)));
    assertEquals(
        404,
        http.send(
                HttpRequest.newBuilder(URI.create(base() + "/payments/" + id))
                    .header("Authorization", "Bearer " + otherKey.secret())
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString())
            .statusCode());
    ExecutionContexts.call(tenant, () -> keys.revoke(key.key().id()));
    assertEquals(
        401,
        http.send(
                HttpRequest.newBuilder(URI.create(base() + "/payments/" + id))
                    .header("Authorization", "Bearer " + key.secret())
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString())
            .statusCode());
  }

  @Test
  void oneRecipientsFailureDoesNotAckOrDelayTheOtherRecipient() throws Exception {
    var first = create("/a");
    var second = create("/b");
    RECEIVER.status.put("/a", 500);
    var created = newPayment("fanout");
    assertTrue(dispatcher.runOnce(webhookService));
    assertTrue(dispatcher.runOnce(webhookService));
    var history = ExecutionContexts.call(tenant, () -> webhooks.deliveries(null)).items();
    assertEquals(2, history.size());
    var a =
        history.stream()
            .filter(d -> d.endpointId().equals(first.endpoint().id()))
            .findFirst()
            .orElseThrow();
    var b =
        history.stream()
            .filter(d -> d.endpointId().equals(second.endpoint().id()))
            .findFirst()
            .orElseThrow();
    assertEquals(a.eventId(), b.eventId());
    assertEquals("PENDING", a.state());
    assertEquals("SUCCEEDED", b.state());
    assertTrue(Instant.parse(a.nextAttemptAt()).isAfter(Instant.now()));
    assertTrue(queue.claim(webhookService).isEmpty());
    RECEIVER.status.put("/a", 200);
    due(a.id());
    assertTrue(dispatcher.runOnce(webhookService));
    assertEquals(2, ExecutionContexts.call(tenant, () -> webhooks.attempts(a.id())).size());
    assertEquals(1, ExecutionContexts.call(tenant, () -> webhooks.attempts(b.id())).size());
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id=? AND event_type='PAYMENT_CREATED'",
                Long.class,
                created));
    assertEquals(
        2L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM merchant_webhook_deliveries WHERE event_id=? AND state='SUCCEEDED'",
                Long.class,
                a.eventId()));
  }

  @Test
  void queuedDeliveryUsesRotatedKeyAndOldSecretIsNeverExposedThroughMetadata() throws Exception {
    var original = create("/a");
    newPayment("rotate");
    var rotated =
        ExecutionContexts.call(tenant, () -> webhooks.rotate(original.endpoint().id(), 0));
    assertNotEquals(original.secret(), rotated.secret());
    assertEquals(2, rotated.endpoint().signingVersion());
    assertThrows(
        BusinessException.class,
        () -> ExecutionContexts.call(tenant, () -> webhooks.rotate(original.endpoint().id(), 0)));
    assertTrue(dispatcher.runOnce(webhookService));
    var delivery = RECEIVER.received.getFirst();
    long timestamp = Long.parseLong(delivery.header("Webhook-Timestamp"));
    assertEquals("2", delivery.header("Webhook-Key-Id"));
    assertTrue(
        WebhookSignatures.verify(
            rotated.secret(),
            timestamp,
            delivery.body(),
            delivery.header("Webhook-Signature"),
            Instant.now()));
    assertFalse(
        WebhookSignatures.verify(
            original.secret(),
            timestamp,
            delivery.body(),
            delivery.header("Webhook-Signature"),
            Instant.now()));
    var metadata = ExecutionContexts.call(tenant, webhooks::endpoints).toString();
    assertFalse(metadata.contains(rotated.secret()));
    assertFalse(rotated.toString().contains(rotated.secret()));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.read(
                tenant,
                () -> runtime.queryForList("SELECT ciphertext FROM merchant_webhook_keys")));
    var encrypted =
        ownerJdbc()
            .queryForMap(
                "SELECT ciphertext,master_version FROM merchant_webhook_keys WHERE endpoint_id=? AND signing_version=2",
                original.endpoint().id());
    assertThrows(
        CryptoService.CryptoOperationException.class,
        () ->
            crypto.decrypt(
                encrypted.get("ciphertext").toString(),
                (Integer) encrypted.get("master_version"),
                WebhookSignatures.aad(otherOrg, "SANDBOX", original.endpoint().id(), 2)));
  }

  @Test
  void expiredLeaseIsReclaimedAndLateAcknowledgementCannotOverwriteTheNewAttempt()
      throws Exception {
    create("/a");
    newPayment("crash");
    var first = queue.claim(webhookService).orElseThrow();
    ownerJdbc()
        .update(
            "UPDATE merchant_webhook_deliveries SET lease_until=clock_timestamp()-interval '1 second' WHERE id=?",
            first.deliveryId());
    var second = queue.claim(webhookService).orElseThrow();
    assertEquals(first.deliveryId(), second.deliveryId());
    assertEquals(first.body(), second.body());
    assertTrue(second.fence() > first.fence());
    assertNotEquals(first.leaseToken(), second.leaseToken());
    assertFalse(queue.finish(webhookService, first, new WebhookTransport.Result(200, null, 0)));
    assertTrue(dispatcher.dispatch(webhookService, second));
    assertFalse(queue.finish(webhookService, first, new WebhookTransport.Result(500, null, 0)));
    var attempts = ExecutionContexts.call(tenant, () -> webhooks.attempts(second.deliveryId()));
    assertEquals(2, attempts.size());
    assertTrue(attempts.stream().anyMatch(a -> "LEASE_EXPIRED".equals(a.errorCode())));
  }

  @Test
  void revokedWorkerOrDisabledEndpointStopsDispatchAndApplicationCredentialCannotClaim()
      throws Exception {
    var endpoint = create("/a");
    newPayment("revoked-worker");
    var claim = queue.claim(webhookService).orElseThrow();
    ownerJdbc().update("UPDATE service_grants SET revoked_at=now() WHERE id=?", webhookGrant);
    assertFalse(dispatcher.dispatch(webhookService, claim));
    assertTrue(RECEIVER.received.isEmpty());
    assertFalse(queue.finish(webhookService, claim, new WebhookTransport.Result(200, null, 0)));
    assertTrue(queue.claim(webhookService).isEmpty());
    var application =
        new WebhookQueue(new DriverManagerDataSource(database, "app_user", runtimePassword));
    assertThrows(java.sql.SQLException.class, () -> application.claim(webhookService));
    ExecutionContexts.call(tenant, () -> webhooks.configure(endpoint.endpoint().id(), 0, false));
    assertFalse(ExecutionContexts.call(tenant, () -> webhooks.replay(claim.deliveryId())));
  }

  @Test
  void receiverSuccessBeforeWorkerCrashIsDeliveredAgainWithTheSameEventAndConsumerDeduplicates()
      throws Exception {
    var endpoint = create("/a");
    newPayment("crash-after-http");
    var first = queue.claim(webhookService).orElseThrow();
    String secret =
        crypto.decrypt(
            first.ciphertext(),
            first.masterVersion(),
            WebhookSignatures.aad(
                org, "SANDBOX", endpoint.endpoint().id(), first.signingVersion()));
    assertEquals(
        200,
        transport
            .send(
                new WebhookTransport.Delivery(
                    first.url(),
                    Environment.SANDBOX,
                    first.eventId(),
                    first.deliveryId(),
                    first.endpointId(),
                    first.signingVersion(),
                    secret,
                    first.body()))
            .status());
    // Simulated process death after receiver commit: the successful response was never ACKed in
    // SQL.
    ownerJdbc()
        .update(
            "UPDATE merchant_webhook_deliveries SET lease_until=clock_timestamp()-interval '1 second' WHERE id=?",
            first.deliveryId());
    assertTrue(dispatcher.runOnce(webhookService));
    assertEquals(2, RECEIVER.received.size());
    assertEquals(1, RECEIVER.businessEvents.size());
    assertEquals(
        RECEIVER.received.getFirst().header("Webhook-Id"),
        RECEIVER.received.getLast().header("Webhook-Id"));
    assertFalse(queue.finish(webhookService, first, new WebhookTransport.Result(200, null, 0)));
  }

  @Test
  void scopeRolesCursorAndReplayRemainTenantBoundAndMachineKeysCannotManageDestinations()
      throws Exception {
    var endpoint = create("/a");
    newPayment("scope");
    assertTrue(dispatcher.runOnce(webhookService));
    var row = ExecutionContexts.call(tenant, () -> webhooks.deliveries(null)).items().getFirst();
    var other = tenant(alice, otherOrg, OrganizationRole.OWNER, Environment.SANDBOX);
    assertTrue(ExecutionContexts.call(other, webhooks::endpoints).isEmpty());
    assertTrue(ExecutionContexts.call(other, () -> webhooks.deliveries(null)).items().isEmpty());
    assertTrue(ExecutionContexts.call(other, () -> webhooks.attempts(row.id())).isEmpty());
    assertFalse(ExecutionContexts.call(other, () -> webhooks.replay(row.id())));
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(other, () -> webhooks.rotate(endpoint.endpoint().id(), 0)));
    var cursor =
        tx.read(
            tenant,
            () ->
                ScopedCursorCodec.encode(
                    "merchant-webhooks", Instant.parse(row.createdAt()), row.id()));
    assertThrows(
        BusinessException.class,
        () -> ExecutionContexts.call(other, () -> webhooks.deliveries(cursor)));
    var financeUser = tenant(bob, org, OrganizationRole.FINANCE, Environment.SANDBOX);
    assertThrows(
        AccessDeniedException.class,
        () -> ExecutionContexts.call(financeUser, webhooks::endpoints));
    var key =
        ExecutionContexts.call(
            tenant,
            () ->
                keys.issue(
                    "Machine",
                    List.of("org:payment:read"),
                    Instant.now().plus(1, ChronoUnit.DAYS)));
    var machine = authentication.authenticate(key.secret(), "no-webhook-management");
    assertThrows(
        AccessDeniedException.class,
        () -> ExecutionContexts.call(machine, () -> webhooks.replay(row.id())));
    assertThrows(
        AccessDeniedException.class,
        () ->
            ExecutionContexts.call(
                machine,
                () -> webhooks.create(RECEIVER.origin() + "/a", List.of("payment.created"))));
    assertThrows(
        DataAccessException.class,
        () ->
            ownerJdbc()
                .update(
                    "UPDATE merchant_webhook_endpoints SET url=? WHERE id=?",
                    RECEIVER.origin() + "/b",
                    endpoint.endpoint().id()));
  }

  @Test
  void repeatedFailuresReachDeadAndReplayBudgetDoesNotDeleteHistoricalAttempts() throws Exception {
    create("/a");
    newPayment("exhaust");
    RECEIVER.status.put("/a", 500);
    for (int i = 0; i < 8; i++) {
      assertTrue(dispatcher.runOnce(webhookService));
      var row = ExecutionContexts.call(tenant, () -> webhooks.deliveries(null)).items().getFirst();
      if (i < 7) due(row.id());
    }
    var row = ExecutionContexts.call(tenant, () -> webhooks.deliveries(null)).items().getFirst();
    assertEquals("DEAD", row.state());
    assertEquals(8, row.attemptCount());
    assertEquals(8, ExecutionContexts.call(tenant, () -> webhooks.attempts(row.id())).size());
    assertTrue(queue.claim(webhookService).isEmpty());
    RECEIVER.status.put("/a", 400);
    for (int i = 0; i < 5; i++) {
      assertTrue(ExecutionContexts.call(tenant, () -> webhooks.replay(row.id())));
      assertTrue(dispatcher.runOnce(webhookService));
    }
    assertFalse(ExecutionContexts.call(tenant, () -> webhooks.replay(row.id())));
    assertEquals(13, ExecutionContexts.call(tenant, () -> webhooks.attempts(row.id())).size());
    assertThrows(
        DataAccessException.class,
        () ->
            ownerJdbc()
                .update("DELETE FROM merchant_webhook_attempts WHERE delivery_id=?", row.id()));
    assertThrows(
        DataAccessException.class,
        () ->
            ownerJdbc()
                .update("UPDATE merchant_webhook_events SET body='{}' WHERE id=?", row.eventId()));
  }

  @Test
  void competingQueueConnectionsCannotLeaseTheSameEndpointConcurrently() throws Exception {
    create("/a");
    newPayment("concurrent");
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(4)) {
      var work =
          new java.util.ArrayList<
              java.util.concurrent.Future<java.util.Optional<WebhookQueue.Claim>>>();
      for (int i = 0; i < 4; i++)
        work.add(
            pool.submit(
                () -> {
                  start.await();
                  return queue.claim(webhookService);
                }));
      start.countDown();
      int leased = 0;
      for (var future : work) if (future.get(20, TimeUnit.SECONDS).isPresent()) leased++;
      assertEquals(1, leased);
    }
  }

  @Test
  void rollbackRollsBackFanoutAndEndpointDisablePausesExistingDeliveries() throws Exception {
    var endpoint = create("/a");
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.write(
                tenant,
                () -> {
                  newPayment("rollback");
                  throw new IllegalStateException("rollback");
                }));
    assertTrue(ExecutionContexts.call(tenant, () -> webhooks.deliveries(null)).items().isEmpty());
    newPayment("pause");
    var disabled =
        ExecutionContexts.call(
            tenant, () -> webhooks.configure(endpoint.endpoint().id(), 0, false));
    assertTrue(queue.claim(webhookService).isEmpty());
    ExecutionContexts.call(
        tenant,
        () ->
            webhooks.configure(endpoint.endpoint().id(), Long.parseLong(disabled.version()), true));
    assertTrue(dispatcher.runOnce(webhookService));
    assertEquals(1, RECEIVER.received.size());
  }

  private MerchantWebhooks.Issued create(String path) {
    return ExecutionContexts.call(
        tenant, () -> webhooks.create(RECEIVER.origin() + path, List.of("payment.created")));
  }

  private void due(UUID delivery) {
    ownerJdbc()
        .update(
            "UPDATE merchant_webhook_deliveries SET next_attempt_at=clock_timestamp() WHERE id=?",
            delivery);
  }

  private String base() {
    return "http://127.0.0.1:" + port + "/api/v1";
  }

  private record Received(byte[] body, Map<String, List<String>> headers) {
    String header(String name) {
      return headers.entrySet().stream()
          .filter(e -> e.getKey().equalsIgnoreCase(name))
          .findFirst()
          .orElseThrow()
          .getValue()
          .getFirst();
    }
  }

  private static final class Receiver {
    final HttpServer server;
    final List<Received> received = new CopyOnWriteArrayList<>();
    final Set<String> businessEvents = ConcurrentHashMap.newKeySet();
    final Map<String, Integer> status = new ConcurrentHashMap<>();

    Receiver() {
      try {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
            "/",
            exchange -> {
              var body = exchange.getRequestBody().readAllBytes();
              var headers = new java.util.HashMap<String, List<String>>();
              exchange
                  .getRequestHeaders()
                  .forEach((name, values) -> headers.put(name, List.copyOf(values)));
              received.add(new Received(body, Map.copyOf(headers)));
              int code = status.getOrDefault(exchange.getRequestURI().getPath(), 200);
              if (code >= 200 && code < 300)
                businessEvents.add(exchange.getRequestHeaders().getFirst("Webhook-Id"));
              exchange.sendResponseHeaders(code, -1);
              exchange.close();
            });
        server.start();
      } catch (java.io.IOException failure) {
        throw new IllegalStateException(failure);
      }
    }

    String origin() {
      return "http://127.0.0.1:" + server.getAddress().getPort();
    }
  }
}
