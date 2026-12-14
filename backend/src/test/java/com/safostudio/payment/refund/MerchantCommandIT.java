package com.safostudio.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.merchant.service.ApiKeyAuthentication;
import com.safostudio.payment.merchant.service.ApiKeys;
import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.refund.repository.RefundExecutionRepository;
import com.safostudio.payment.refund.service.RefundExecutionService;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.worker.service.ExecutionQueue;
import com.safostudio.payment.worker.service.ExecutionRunner;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.config.location=classpath:application-access-test.yaml",
      "spring.datasource.hikari.maximum-pool-size=6"
    })
class MerchantCommandIT extends RefundFixture {
  @Autowired ApiKeys keys;
  @Autowired ApiKeyAuthentication authentication;
  @Autowired RefundExecutionService refundExecution;
  @Autowired RefundExecutionRepository refundStore;

  @Value("${local.server.port}")
  int port;

  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();
  private UUID routingRule;

  @BeforeEach
  void policy() {
    routingRule = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO merchant_execution_policies VALUES(?,'SANDBOX',?,?)", org, entity, grant);
    ownerJdbc()
        .update(
            "INSERT INTO routing_rules(id,organization_id,environment,merchant_provider_account_id,method,currency,priority,enabled) VALUES(?,?,'SANDBOX',?,'CARD','USD',10,true)",
            routingRule,
            org,
            binding);
  }

  @Test
  void refundListUsesPaymentScopedCursorAndKeepsArrayResponse() throws Exception {
    var key = issue("org:payment:read", "org:refund:read");
    var older = request("older", "10");
    var newer = request("newer", "10");
    String path = "/payments/" + payment + "/refunds?limit=1";
    var first = get(path, key.secret());
    assertEquals(200, first.statusCode(), first.body());
    assertEquals(newer.toString(), json.readTree(first.body()).get(0).path("id").asString());
    var cursor = first.headers().firstValue("X-Next-Cursor").orElseThrow();
    var second = get(path + "&after=" + cursor, key.secret());
    assertEquals(older.toString(), json.readTree(second.body()).get(0).path("id").asString());
    assertTrue(second.headers().firstValue("X-Next-Cursor").isEmpty());
    var other = newPayment("other-cursor");
    assertEquals(
        400, get("/payments/" + other + "/refunds?after=" + cursor, key.secret()).statusCode());
    assertEquals(400, get("/payments/" + payment + "/refunds?limit=51", key.secret()).statusCode());
  }

  @Test
  void concurrentHttpCreationReplaysTheSamePaymentAndRoutingSnapshotWithoutRepeatingEffects()
      throws Exception {
    var key = issue("org:payment:read", "org:payment:create");
    String body = paymentBody("merchant-order", "10.00");
    UUID created;
    try (var pool = Executors.newFixedThreadPool(4)) {
      var futures = new java.util.ArrayList<java.util.concurrent.Future<HttpResponse<String>>>();
      for (int i = 0; i < 4; i++)
        futures.add(pool.submit(() -> post("/payments", body, key.secret(), "order-key")));
      var ids = new java.util.HashSet<UUID>();
      for (var future : futures) {
        var response = future.get(20, TimeUnit.SECONDS);
        assertEquals(202, response.statusCode(), response.body());
        ids.add(id(response));
      }
      assertEquals(1, ids.size());
      created = ids.iterator().next();
    }
    String snapshot = routingSnapshot(created);
    var decision = json.readTree(snapshot);
    assertEquals("2", decision.path("version").toString());
    assertEquals("PRIORITY_RULE", decision.path("selection").asString());
    assertEquals(routingRule.toString(), decision.path("ruleId").asString());
    assertEquals("0", decision.path("ruleVersion").toString());
    assertEquals("10", decision.path("priority").toString());
    ownerJdbc()
        .update("UPDATE routing_rules SET enabled=false,version=version+1 WHERE id=?", routingRule);
    assertEquals(created, id(post("/payments", body, key.secret(), "order-key")));
    assertEquals(created, id(post("/payments", body, key.secret(), "alias-key")));
    assertEquals(snapshot, routingSnapshot(created));
    assertEquals(
        409,
        post("/payments", paymentBody("changed", "10.00"), key.secret(), "order-key").statusCode());
    assertEquals(
        409,
        post("/payments", paymentBody("merchant-order", "11.00"), key.secret(), "another-key")
            .statusCode());
    assertEquals(
        400,
        post("/payments", paymentBody("new-order", "10.00"), key.secret(), "new-key").statusCode());
    var runner = new ExecutionRunner(executions, tx, provider);
    var queue = queue();
    runner.run(queue.claim(service, 60).orElseThrow());
    runner.run(queue.claim(service, 60).orElseThrow());
    assertTrue(get("/payments/" + created, key.secret()).body().contains("SUCCEEDED"));
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM ledger_journals WHERE payment_id=? AND effect='CAPTURE'",
                Long.class,
                created));
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT a.submission_count FROM provider_attempts a JOIN payment_operations p ON p.id=a.operation_id WHERE p.payment_id=?",
                Integer.class,
                created));
    assertEquals(
        "API_KEY",
        ownerJdbc()
            .queryForObject(
                "SELECT actor_kind FROM outbox_events WHERE aggregate_id=? AND event_type='PAYMENT_CREATED'",
                String.class,
                created));
    assertEquals(
        key.key().id(),
        ownerJdbc()
            .queryForObject(
                "SELECT actor_id FROM outbox_events WHERE aggregate_id=? AND event_type='PAYMENT_CREATED'",
                UUID.class,
                created));
    var other = tenant(alice, otherOrg, OrganizationRole.OWNER, Environment.SANDBOX);
    var foreign =
        ExecutionContexts.call(other, () -> keys.issue("B", List.of("org:payment:read"), expiry()));
    assertEquals(404, get("/payments/" + created, foreign.secret()).statusCode());
    ExecutionContexts.call(tenant, () -> keys.revoke(key.key().id()));
    assertEquals(401, post("/payments", body, key.secret(), "order-key").statusCode());
  }

  @Test
  void apiRefundKeepsMachineIdentityAndRequiresCurrentIndependentFinanceApproval()
      throws Exception {
    var key = issue("org:payment:read", "org:refund:read", "org:refund:request");
    String body =
        "{\"amount\":\"10.00\",\"currency\":\"USD\",\"reason\":\"Customer request | Возврат\"}";
    var response = post("/payments/" + payment + "/refunds", body, key.secret(), "refund-api");
    assertEquals(202, response.statusCode(), response.body());
    UUID refund = id(response);
    assertEquals(
        refund, id(post("/payments/" + payment + "/refunds", body, key.secret(), "refund-api")));
    var row = ownerJdbc().queryForMap("SELECT * FROM refund_requests WHERE id=?", refund);
    assertNull(row.get("requested_by"));
    assertNull(row.get("authentication_version"));
    assertNull(row.get("membership_version"));
    assertEquals("API_KEY", row.get("maker_kind"));
    assertEquals(key.key().id(), row.get("maker_id"));
    assertEquals(
        "API_KEY",
        ownerJdbc()
            .queryForObject(
                "SELECT actor_kind FROM outbox_events WHERE id=?", String.class, evidence(refund)));
    var machine = authentication.authenticate(key.secret(), "cannot-approve");
    assertThrows(
        AccessDeniedException.class,
        () ->
            ExecutionContexts.call(
                machine, () -> contracts.approve(UUID.randomUUID(), "0".repeat(64))));
    assertThrows(
        DataAccessException.class,
        () ->
            ExecutionContexts.call(
                executor, () -> refundExecution.execute(refund, expiry(), 5000)));
    UUID approval = prepare(refund);
    var approved = tx.read(executor, () -> ledger.approval(approval));
    assertTrue(approved.payload().contains("API_KEY"));
    assertTrue(approved.payload().contains(key.key().id().toString()));
    ownerJdbc()
        .update(
            "INSERT INTO platform_user_roles(user_id,role) VALUES(?,'PLATFORM_FINANCE')", alice);
    var issuerFinance =
        new ExecutionContext(
            ExecutionContext.Scope.PLATFORM,
            ExecutionContext.Actor.USER,
            alice,
            alice + "@refund.example",
            0,
            null,
            entity,
            Environment.SANDBOX,
            Set.of("platform:ledger:approve"),
            0,
            "issuer-self-approval",
            null,
            null,
            null,
            null,
            Instant.now());
    assertThrows(
        DataAccessException.class,
        () ->
            ExecutionContexts.call(
                issuerFinance, () -> contracts.approve(approval, approved.payloadHash())));
    ExecutionContexts.call(finance, () -> contracts.approve(approval, approved.payloadHash()));
    ExecutionContexts.call(executor, () -> refundExecution.execute(refund, expiry(), 5000));
    var runner = new ExecutionRunner(refundStore, tx, provider);
    var queue = queue();
    runner.run(queue.claim(service, 60).orElseThrow());
    runner.run(queue.claim(service, 60).orElseThrow());
    amounts("10", "0", "90");
    assertTrue(get("/payments/" + payment + "/refunds", key.secret()).body().contains("SUCCEEDED"));
  }

  @Test
  void revokingMachineMakerBeforeDispatchPreventsNewSubmissionAndKeepsApprovalEvidenceImmutable()
      throws Exception {
    var key = issue("org:payment:read", "org:refund:read", "org:refund:request");
    var response =
        post(
            "/payments/" + payment + "/refunds",
            "{\"amount\":\"10\",\"currency\":\"USD\",\"reason\":\"revocation test\"}",
            key.secret(),
            "revoked-refund");
    assertEquals(202, response.statusCode(), response.body());
    var refund = id(response);
    approve(refund);
    ExecutionContexts.call(tenant, () -> keys.revoke(key.key().id()));
    assertThrows(
        DataAccessException.class,
        () ->
            ExecutionContexts.call(
                executor, () -> refundExecution.execute(refund, expiry(), 5000)));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM refund_operations WHERE refund_id=?", Long.class, refund));
    assertThrows(
        DataAccessException.class,
        () ->
            ownerJdbc().update("UPDATE refund_requests SET maker_id=? WHERE id=?", alice, refund));
  }

  @Test
  void
      commandValidationRejectsUnknownAuthorityFieldsNumericAmountsDuplicateFieldsTrailingJsonAndLargeBodies()
          throws Exception {
    var key = issue("org:payment:read", "org:payment:create");
    var base = paymentBody("validation-order", "10");
    assertEquals(400, post("/payments", base, key.secret(), null).statusCode());
    for (var bad :
        List.of(
            base.replace("\"10\"", "10"),
            base.substring(0, base.length() - 1) + ",\"serviceGrantId\":\"" + grant + "\"}",
            base + " {}",
            base.substring(0, base.length() - 1) + ",\"amount\":\"20\"}",
            paymentBody("validation-order", "0.001")))
      assertEquals(400, post("/payments", bad, key.secret(), "validation-key").statusCode(), bad);
    assertEquals(413, post("/payments", " ".repeat(8193), key.secret(), "large-key").statusCode());
    var chunked =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/payments"))
            .header("Authorization", "Bearer " + key.secret())
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", "chunked-large")
            .POST(
                HttpRequest.BodyPublishers.ofInputStream(
                    () ->
                        new java.io.ByteArrayInputStream(
                            " ".repeat(8193).getBytes(java.nio.charset.StandardCharsets.UTF_8))))
            .build();
    assertEquals(413, http.send(chunked, HttpResponse.BodyHandlers.ofString()).statusCode());
    assertEquals(404, get("/unknown", key.secret()).statusCode());
    assertEquals(405, get("/payments", key.secret()).statusCode());
    var readonly = issue("org:payment:read");
    assertEquals(403, post("/payments", base, readonly.secret(), "readonly").statusCode());
    ownerJdbc().update("DELETE FROM merchant_execution_policies WHERE organization_id=?", org);
    assertEquals(503, post("/payments", base, key.secret(), "unprovisioned").statusCode());
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM merchant_payment_commands WHERE organization_id=?",
                Long.class,
                org));
  }

  @Test
  void concurrentApiRefundRequestsCannotAllocateMoreThanTheOriginalCapture() throws Exception {
    var key = issue("org:payment:read", "org:refund:read", "org:refund:request");
    try (var pool = Executors.newFixedThreadPool(4)) {
      var tasks = new java.util.ArrayList<java.util.concurrent.Future<HttpResponse<String>>>();
      for (int i = 0; i < 4; i++) {
        String idempotency = "competing-api-refund-" + i;
        tasks.add(
            pool.submit(
                () ->
                    post(
                        "/payments/" + payment + "/refunds",
                        "{\"amount\":\"60\",\"currency\":\"USD\",\"reason\":\"Concurrent request\"}",
                        key.secret(),
                        idempotency)));
      }
      int accepted = 0;
      for (var task : tasks) {
        var response = task.get(20, TimeUnit.SECONDS);
        if (response.statusCode() == 202) accepted++;
        else assertEquals(409, response.statusCode(), response.body());
      }
      assertEquals(1, accepted);
    }
    amounts("0", "60", "40");
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM ledger_reservations WHERE payment_id=?",
                Long.class,
                payment));
  }

  @Test
  void replacementKeyCanCancelOnlyUnreservedMachineRequestsWithoutOrphaningQuota()
      throws Exception {
    var original = issue("org:payment:read", "org:refund:read", "org:refund:request");
    var accepted =
        post(
            "/payments/" + payment + "/refunds",
            "{\"amount\":\"10\",\"currency\":\"USD\",\"reason\":\"Pending integration request\"}",
            original.secret(),
            "cancel-after-key-revocation");
    assertEquals(202, accepted.statusCode(), accepted.body());
    var refund = id(accepted);
    ExecutionContexts.call(tenant, () -> keys.revoke(original.key().id()));
    var replacement = issue("org:payment:read", "org:refund:read", "org:refund:request");
    assertEquals(200, cancel(payment, refund, replacement.secret()).statusCode());
    assertEquals(200, cancel(payment, refund, replacement.secret()).statusCode());
    amounts("0", "0", "100");
    assertEquals(
        original.key().id(),
        ownerJdbc()
            .queryForObject("SELECT maker_id FROM refund_requests WHERE id=?", UUID.class, refund));
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id=? AND event_type='REFUND_REQUEST_CANCELLED'",
                Long.class,
                refund));
    assertEquals(
        replacement.key().id(),
        ownerJdbc()
            .queryForObject(
                "SELECT actor_id FROM outbox_events WHERE aggregate_id=? AND event_type='REFUND_REQUEST_CANCELLED'",
                UUID.class,
                refund));
    assertEquals(401, cancel(payment, refund, original.secret()).statusCode());
    assertEquals(404, cancel(UUID.randomUUID(), refund, replacement.secret()).statusCode());
    var human = request("human-request", "10");
    assertEquals(403, cancel(payment, human, replacement.secret()).statusCode());
    amounts("0", "10", "90");
    var other = tenant(alice, otherOrg, OrganizationRole.OWNER, Environment.SANDBOX);
    var foreign =
        ExecutionContexts.call(
            other,
            () ->
                keys.issue(
                    "Foreign",
                    List.of("org:payment:read", "org:refund:read", "org:refund:request"),
                    expiry()));
    assertEquals(404, cancel(payment, refund, foreign.secret()).statusCode());
  }

  @Test
  void merchantCancellationCannotReleaseAnExistingMonetaryReservation() throws Exception {
    var key = issue("org:payment:read", "org:refund:read", "org:refund:request");
    var accepted =
        post(
            "/payments/" + payment + "/refunds",
            "{\"amount\":\"10\",\"currency\":\"USD\",\"reason\":\"Reserved request\"}",
            key.secret(),
            "reserved-cancel");
    assertEquals(202, accepted.statusCode(), accepted.body());
    var refund = id(accepted);
    var approval = approve(refund);
    ExecutionContexts.call(executor, () -> contracts.reserve(approval));
    ExecutionContexts.call(tenant, () -> keys.revoke(key.key().id()));
    var replacement = issue("org:payment:read", "org:refund:read", "org:refund:request");
    assertEquals(409, cancel(payment, refund, replacement.secret()).statusCode());
    amounts("0", "10", "90");
    assertEquals(
        "OPEN",
        ownerJdbc()
            .queryForObject(
                "SELECT state FROM ledger_reservations WHERE id=?", String.class, approval));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id=? AND event_type='REFUND_REQUEST_CANCELLED'",
                Long.class,
                refund));
  }

  private HttpResponse<String> cancel(UUID paymentId, UUID refundId, String secret)
      throws Exception {
    return http.send(
        HttpRequest.newBuilder(
                URI.create(
                    "http://127.0.0.1:"
                        + port
                        + "/api/v1/payments/"
                        + paymentId
                        + "/refunds/"
                        + refundId
                        + "/cancel"))
            .header("Authorization", "Bearer " + secret)
            .POST(HttpRequest.BodyPublishers.noBody())
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void sandboxMerchantWorkerNeverClaimsLiveTasksEvenWhenTheServiceIdentityIsShared()
      throws Exception {
    var liveGrant = UUID.randomUUID();
    var liveTask = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at) VALUES(?,'PLATFORM',?,?,'LIVE',?,ARRAY['platform:payment:execute','platform:task:execute','platform:ledger:post','platform:provider_secret:execute'],now()+interval '1 hour')",
            liveGrant,
            entity,
            entity,
            service);
    ownerJdbc()
        .update(
            "INSERT INTO worker_tasks(id,scope_kind,scope_id,platform_entity_id,environment,task_kind,task_type,aggregate_id,service_grant_id,service_id,payload,schema_version,correlation_id,next_attempt_at) VALUES(?,'PLATFORM',?,?,'LIVE','SAGA','PAYMENT_EXECUTE',?,?,?,'{}',1,'must-not-dispatch-live',clock_timestamp()-interval '1 day')",
            liveTask,
            entity,
            entity,
            UUID.randomUUID(),
            liveGrant,
            service);
    newPayment("sandbox-claim");
    var claim = queue().claim(service, 60).orElseThrow();
    assertEquals(Environment.SANDBOX, claim.scope().environment());
    assertEquals(
        "PENDING",
        ownerJdbc()
            .queryForObject("SELECT status FROM worker_tasks WHERE id=?", String.class, liveTask));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject("SELECT fence FROM worker_tasks WHERE id=?", Long.class, liveTask));
  }

  private ApiKeys.Issued issue(String... scopes) {
    return ExecutionContexts.call(tenant, () -> keys.issue("Merchant", List.of(scopes), expiry()));
  }

  private Instant expiry() {
    return Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
  }

  private ExecutionQueue queue() {
    return new ExecutionQueue(new DriverManagerDataSource(database, "app_worker", runtimePassword));
  }

  private String paymentBody(String reference, String amount) {
    return "{\"amount\":\""
        + amount
        + "\",\"currency\":\"USD\",\"method\":\"CARD\",\"merchantReference\":\""
        + reference
        + "\"}";
  }

  @Test
  void automaticRoutingSkipsAmountIneligibleRuleAndExplicitBindingHasNoRule() throws Exception {
    var preferredAccount = UUID.randomUUID();
    var preferredBinding = UUID.randomUUID();
    var preferredRule = UUID.randomUUID();
    var jdbc = ownerJdbc();
    jdbc.update(
        "INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region,status,sales_enabled) SELECT ?,platform_entity_id,environment,provider_id,sandbox_only,region,'ACTIVE',true FROM provider_accounts WHERE id=?",
        preferredAccount,
        root);
    jdbc.update(
        "INSERT INTO provider_account_capabilities VALUES(?,'SANDBOX',?,'CARD','USD',true,true,true,0.01,5)",
        entity,
        preferredAccount);
    jdbc.update(
        "INSERT INTO merchant_provider_accounts(id,organization_id,environment,platform_entity_id,provider_account_id,verification_status,sales_enabled) VALUES(?,?,'SANDBOX',?,?,'VERIFIED',true)",
        preferredBinding,
        org,
        entity,
        preferredAccount);
    jdbc.update(
        "INSERT INTO merchant_provider_capabilities VALUES(?,'SANDBOX',?,'CARD','USD',true,true,true)",
        org,
        preferredBinding);
    jdbc.update(
        "INSERT INTO routing_rules(id,organization_id,environment,merchant_provider_account_id,method,currency,priority,enabled) VALUES(?,?,'SANDBOX',?,'CARD','USD',0,true)",
        preferredRule,
        org,
        preferredBinding);

    var key = issue("org:payment:create", "org:payment:read");
    var small = post("/payments", paymentBody("small-order", "5"), key.secret(), "small-key");
    assertEquals(202, small.statusCode(), small.body());
    var smallDecision = json.readTree(routingSnapshot(id(small)));
    assertEquals(preferredBinding.toString(), smallDecision.path("bindingId").asString());
    assertEquals(preferredRule.toString(), smallDecision.path("ruleId").asString());

    var large = post("/payments", paymentBody("large-order", "5.01"), key.secret(), "large-key");
    assertEquals(202, large.statusCode(), large.body());
    var largeDecision = json.readTree(routingSnapshot(id(large)));
    assertEquals(binding.toString(), largeDecision.path("bindingId").asString());
    assertEquals(routingRule.toString(), largeDecision.path("ruleId").asString());

    String explicitBody =
        """
        {"amount":"5","currency":"USD","method":"CARD","merchantReference":"explicit-order","bindingId":"%s"}
        """
            .formatted(binding);
    var explicit = post("/payments", explicitBody, key.secret(), "explicit-key");
    assertEquals(202, explicit.statusCode(), explicit.body());
    var explicitDecision = json.readTree(routingSnapshot(id(explicit)));
    assertEquals(binding.toString(), explicitDecision.path("bindingId").asString());
    assertEquals("EXPLICIT_BINDING", explicitDecision.path("selection").asString());
    assertTrue(explicitDecision.path("ruleId").isMissingNode());
  }

  private String routingSnapshot(UUID paymentId) {
    return ownerJdbc()
        .queryForObject(
            "SELECT routing_snapshot::text FROM payment_operations WHERE payment_id=?",
            String.class,
            paymentId);
  }

  private UUID id(HttpResponse<String> response) {
    return UUID.fromString(json.readTree(response.body()).path("id").asString());
  }

  private HttpResponse<String> get(String path, String key) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
            .header("Authorization", "Bearer " + key)
            .GET()
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> post(String path, String body, String key, String idempotency)
      throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
            .header("Authorization", "Bearer " + key)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    if (idempotency != null) request.header("Idempotency-Key", idempotency);
    return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
