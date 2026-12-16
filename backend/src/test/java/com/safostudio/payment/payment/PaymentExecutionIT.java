package com.safostudio.payment.payment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.ledger.idempotency.repository.IdempotencyRepository;
import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.payment.domain.PaymentCommand;
import com.safostudio.payment.payment.repository.PaymentExecutionRepository;
import com.safostudio.payment.payment.service.PaymentCommands;
import com.safostudio.payment.provider.adapter.ProviderRequest;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.adapter.ProviderResult.Outcome;
import com.safostudio.payment.provider.domain.ProviderAttempt;
import com.safostudio.payment.provider.service.ProviderExecution;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.exception.ErrorCode;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.rls.RlsDataSource;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Actor;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContext.Scope;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.worker.domain.ExecutionPlan;
import com.safostudio.payment.worker.domain.WorkerLease;
import com.safostudio.payment.worker.repository.WorkerClaims;
import com.safostudio.payment.worker.service.ExecutionRunner;
import com.safostudio.payment.worker.service.ExecutionRunner.Boundary;
import com.safostudio.payment.worker.service.ExecutionStore;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Runtime-role recovery/failure injection against payment_test only. No automatic worker. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "spring.config.location=classpath:application-access-test.yaml")
@ActiveProfiles("access-test")
class PaymentExecutionIT {
  @Value("${spring.flyway.url}")
  String database;

  @Value("${spring.flyway.user}")
  String ownerUser;

  @Value("${spring.flyway.password}")
  String ownerPassword;

  @Value("${spring.datasource.password}")
  String runtimePassword;

  @Autowired PaymentCommands commands;
  @Autowired PaymentExecutionRepository repository;
  @Autowired ExecutionTransactions tx;
  @Autowired IdempotencyRepository keys;
  @Autowired JdbcTemplate runtime;
  @Autowired ProviderExecution realProvider;

  UUID entity, root, book, org, otherOrg, user, binding, otherBinding, service, grant;
  ExecutionContext tenant, otherTenant;
  Instant deadline;
  ExternalProvider external;
  WorkerClaims queue;

  @BeforeEach
  void fixture() throws Exception {
    assertTrue(database.endsWith("/payment_test"));
    entity = UUID.randomUUID();
    root = UUID.randomUUID();
    book = UUID.randomUUID();
    org = UUID.randomUUID();
    otherOrg = UUID.randomUUID();
    user = UUID.randomUUID();
    binding = UUID.randomUUID();
    otherBinding = UUID.randomUUID();
    service = UUID.randomUUID();
    grant = UUID.randomUUID();
    deadline = Instant.now().plus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
    try (var c = owner()) {
      c.setAutoCommit(false);
      sql(c, "INSERT INTO platform_entities(id,name) VALUES(?,'Execution fixture')", entity);
      sql(
          c,
          "INSERT INTO books(id,platform_entity_id,environment,currency) VALUES(?,?,'SANDBOX','USD')",
          book,
          entity);
      sql(
          c,
          "INSERT INTO users(id,email,first_name,last_name,status,email_verified_at) VALUES(?,?,'Execution','Fixture','ACTIVE',now())",
          user,
          user + "@execution.example");
      sql(
          c,
          "INSERT INTO organizations(id,name,created_by) VALUES(?,'Execution A',?),(?,'Execution B',?)",
          org,
          user,
          otherOrg,
          user);
      for (var o : List.of(org, otherOrg))
        sql(
            c,
            "INSERT INTO organization_memberships(id,organization_id,user_id,role) VALUES(?,?,?,'OWNER')",
            UUID.randomUUID(),
            o,
            user);
      sql(
          c,
          "INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region,status,sales_enabled) VALUES(?,?,'SANDBOX','10000000-0000-0000-0000-000000000002',true,'TEST','ACTIVE',true)",
          root,
          entity);
      for (var method : List.of("CARD", "BANK_TRANSFER"))
        sql(
            c,
            "INSERT INTO provider_account_capabilities VALUES(?,'SANDBOX',?,?,'USD',true,true,true,0.01,1000000)",
            entity,
            root,
            method);
      for (var pair : List.of(new UUID[] {org, binding}, new UUID[] {otherOrg, otherBinding})) {
        sql(
            c,
            "INSERT INTO merchant_provider_accounts(id,organization_id,environment,platform_entity_id,provider_account_id,verification_status,sales_enabled,refunds_enabled) VALUES(?,?,'SANDBOX',?,?,'VERIFIED',true,true)",
            pair[1],
            pair[0],
            entity,
            root);
        for (var method : List.of("CARD", "BANK_TRANSFER"))
          sql(
              c,
              "INSERT INTO merchant_provider_capabilities VALUES(?,'SANDBOX',?,?,'USD',true,true,true)",
              pair[0],
              pair[1],
              method);
      }
      sql(
          c,
          "INSERT INTO service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at) VALUES(?,'PLATFORM',?,?,'SANDBOX',?,ARRAY['platform:payment:execute','platform:task:execute','platform:ledger:post','platform:provider_secret:execute'],now()+interval '1 hour')",
          grant,
          entity,
          entity,
          service);
      sql(
          c,
          "INSERT INTO worker_assignments(login_role,service_id) VALUES('app_worker',?)",
          service);
      c.commit();
    }
    tenant = tenant(org, Environment.SANDBOX);
    otherTenant = tenant(otherOrg, Environment.SANDBOX);
    external = new ExternalProvider();
    queue = new WorkerClaims(new DriverManagerDataSource(database, "app_worker", runtimePassword));
  }

  @AfterEach
  void contextIsCleared() {
    assertNull(ExecutionContexts.current());
  }

  @Test
  void salesHoldStopsNewAndUnsentSalesButPreservesQueriesAndOtherTenants() throws Exception {
    var remotePayment = create(command("prepared-before-hold", "100"));
    var first = claimPayment(remotePayment);
    var original = tx.write(first.execution(), () -> repository.prepare(first));
    assertEquals(ExecutionPlan.Action.SUBMIT, original.action());
    assertTrue(
        tx.write(
            first.execution(),
            () -> repository.recordResult(first, original, ProviderResult.unknown("LOST"), 0)));
    var unsent = create(command("unsent-before-hold", "100"));

    var operator = platformUser(user, "PLATFORM_ADMIN", "platform:provider_account:manage");
    assertTrue(
        tx.write(
            operator,
            () ->
                runtime.queryForObject(
                    "SELECT set_organization_sales_hold(?,true)", Boolean.class, org)));
    assertThrows(DataAccessException.class, () -> create(command("blocked-by-hold", "100")));
    assertEquals(remotePayment, create(command("prepared-before-hold", "100")));

    var unsentLease = claimPayment(unsent);
    assertEquals(
        ExecutionPlan.Action.ACK,
        tx.write(unsentLease.execution(), () -> repository.prepare(unsentLease)).action());
    var recovery = claimPayment(remotePayment);
    var query = tx.write(recovery.execution(), () -> repository.prepare(recovery));
    assertEquals(ExecutionPlan.Action.QUERY, query.action());
    assertEquals(original.providerOperationId(), query.providerOperationId());

    var other =
        new PaymentCommand(
            otherBinding,
            Money.parse("100", "USD"),
            "CARD",
            "other-tenant",
            "other-tenant",
            deadline,
            5000);
    assertTrue(ExecutionContexts.call(otherTenant, () -> commands.create(other, grant)) != null);
    assertFalse(
        tx.write(
            operator,
            () ->
                runtime.queryForObject(
                    "SELECT set_organization_sales_hold(?,false)", Boolean.class, org)));
    assertTrue(create(command("after-hold", "100")) != null);
  }

  @Test
  void supportRequiresAnOwnerGrantForThisPaymentAndLogsAccessForTheTenant() {
    var supportUser = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO users(id,email,first_name,last_name,status,email_verified_at) VALUES(?,?,'Support','Fixture','ACTIVE',now())",
            supportUser,
            supportUser + "@execution.example");
    var support = platformUser(supportUser, "PLATFORM_SUPPORT", "platform:case:read");
    var payment = create(command("support-timeline", "100"));
    var secondPayment = create(command("other-support-timeline", "100"));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                support,
                () ->
                    runtime.queryForObject(
                        "SELECT operational_payment_timeline(?,NULL)::text",
                        String.class,
                        payment)));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                otherTenant,
                () ->
                    runtime.queryForObject(
                        "SELECT grant_payment_support(?,?)", UUID.class, payment, supportUser)));

    var supportGrant =
        tx.write(
            tenant,
            () ->
                runtime.queryForObject(
                    "SELECT grant_payment_support(?,?)", UUID.class, payment, supportUser));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                support,
                () ->
                    runtime.queryForObject(
                        "SELECT operational_payment_timeline(?,?)::text",
                        String.class,
                        secondPayment,
                        supportGrant)));
    var timeline =
        tx.write(
            support,
            () ->
                runtime.queryForObject(
                    "SELECT operational_payment_timeline(?,?)::text",
                    String.class,
                    payment,
                    supportGrant));
    assertTrue(timeline.contains(payment.toString()));
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM audit_log WHERE organization_id=? AND subject_id=? AND action='PAYMENT_SUPPORT_VIEWED'",
                Long.class,
                org,
                payment));

    assertTrue(
        tx.write(
            tenant,
            () ->
                runtime.queryForObject(
                    "SELECT revoke_payment_support(?)", Boolean.class, supportGrant)));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                support,
                () ->
                    runtime.queryForObject(
                        "SELECT operational_payment_timeline(?,?)::text",
                        String.class,
                        payment,
                        supportGrant)));
  }

  @Test
  void acceptedCommandIsAtomicAndReplayNeverChangesRoutingOrCreatesAnotherOperation() {
    var command = command("same-key", "100");
    var payment = create(command);
    ownerJdbc().update("UPDATE provider_accounts SET sales_enabled=false WHERE id=?", root);
    assertEquals(payment, create(command));
    assertEquals(1, count("payment_operations"));
    assertEquals(1, count("provider_attempts"));
    assertEquals(1, count("worker_tasks"));
    assertEquals("CREATED", status(payment).state());
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id=? AND event_type='PAYMENT_CREATED'",
                Long.class,
                payment));
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM audit_log WHERE subject_id=? AND action='PAYMENT_CREATED'",
                Long.class,
                payment));
    var conflict = assertThrows(BusinessException.class, () -> create(command("same-key", "101")));
    assertEquals(ErrorCode.CONFLICT, conflict.getCode());
  }

  @Test
  void coordinatorRollbackRemovesIntentAttemptTaskReceiptAuditAndOutboxTogether() {
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.write(
                tenant,
                () -> {
                  commands.create(command("rollback", "100"), grant);
                  throw new IllegalStateException("injected rollback");
                }));
    for (var table :
        List.of(
            "payments",
            "payment_operations",
            "provider_attempts",
            "worker_tasks",
            "payment_command_receipts",
            "audit_log",
            "outbox_events")) assertEquals(0, count(table), table);
  }

  @Test
  void independentConnectionsCompeteForTheSameKeyWithoutDuplicateIntent() throws Exception {
    var ds = new RlsDataSource(new DriverManagerDataSource(database, "app_user", runtimePassword));
    var concurrentCommands =
        new PaymentCommands(
            new PaymentExecutionRepository(new JdbcTemplate(ds)),
            new ExecutionTransactions(new DataSourceTransactionManager(ds)));
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(6)) {
      var futures = new ArrayList<java.util.concurrent.Future<UUID>>();
      for (int i = 0; i < 6; i++)
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return ExecutionContexts.call(
                      tenant, () -> concurrentCommands.create(command("competing", "100"), grant));
                }));
      start.countDown();
      var first = futures.getFirst().get(20, TimeUnit.SECONDS);
      for (var future : futures) assertEquals(first, future.get(20, TimeUnit.SECONDS));
    }
    assertEquals(1, count("payments"));
    assertEquals(1, count("provider_attempts"));
    assertEquals(1, count("worker_tasks"));
  }

  @Test
  void receiptAndMerchantReferenceSurviveResponseCacheExpiryWhileProcessingKeysAreRetained() {
    var original = command("expiry", "100");
    var payment = create(original);
    ownerJdbc()
        .update(
            "UPDATE idempotency_keys SET expires_at=now()-interval '1 day' WHERE organization_id=?",
            org);
    assertEquals(1, tx.write(tenant, () -> keys.deleteExpired(Instant.now())));
    assertEquals(payment, create(original));
    assertEquals(
        payment,
        create(
            new PaymentCommand(
                binding,
                Money.parse("100.00", "USD"),
                "CARD",
                original.merchantReference(),
                "different-key",
                deadline,
                5000)));
    tx.write(
        tenant,
        () -> {
          keys.reserve(
              "payment:create", "unfinished", "a".repeat(64), Instant.now().minusSeconds(1));
          return null;
        });
    assertEquals(0, tx.write(tenant, () -> keys.deleteExpired(Instant.now())));
    assertEquals(1, count("payment_operations"));
  }

  @Test
  void foreignOrganizationEnvironmentAndHumanWorkerCommandsAreDenied() throws Exception {
    var payment = create(command("isolated", "100"));
    assertTrue(ExecutionContexts.call(otherTenant, () -> commands.status(payment)).isEmpty());
    assertTrue(
        ExecutionContexts.call(tenant(org, Environment.LIVE), () -> commands.status(payment))
            .isEmpty());
    assertEquals(
        0,
        tx.read(
            otherTenant,
            () -> runtime.queryForObject("SELECT count(*) FROM provider_attempts", Integer.class)));
    var foreign =
        new PaymentCommand(
            binding, Money.parse("100", "USD"), "CARD", null, "foreign", deadline, 5000);
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(otherTenant, () -> commands.create(foreign, grant)));
    var lease = claim();
    assertThrows(
        AccessDeniedException.class, () -> tx.write(tenant, () -> repository.prepare(lease)));
    var second =
        ExecutionContexts.call(
            otherTenant,
            () ->
                commands.create(
                    new PaymentCommand(
                        otherBinding,
                        Money.parse("100", "USD"),
                        "CARD",
                        null,
                        "isolated",
                        deadline,
                        5000),
                    grant));
    assertNotEquals(payment, second);
  }

  @Test
  void runtimeCannotChangeExecutionIdentityAppendEvidenceOrForgeFinancialTaskLease()
      throws Exception {
    create(command("immutable", "100"));
    var lease = claim();
    for (var sql :
        List.of(
            "UPDATE provider_attempts SET provider_operation_id=gen_random_uuid()",
            "UPDATE payment_operations SET amount=1",
            "DELETE FROM payment_command_receipts",
            "INSERT INTO provider_attempt_observations(id) VALUES(gen_random_uuid())",
            "UPDATE payments SET status='SUCCEEDED'"))
      assertThrows(
          DataAccessException.class,
          () ->
              tx.write(
                  lease.execution(),
                  () -> {
                    runtime.update(sql);
                    return null;
                  }));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                lease.execution(),
                () -> {
                  runtime.update(
                      "UPDATE worker_tasks SET lease_until=now()+interval '1 day' WHERE id=?",
                      lease.taskId());
                  return null;
                }));
    assertThrows(
        DataAccessException.class,
        () ->
            ownerJdbc()
                .update(
                    "UPDATE provider_attempts SET provider_operation_id=gen_random_uuid() WHERE platform_entity_id=?",
                    entity));
    assertThrows(
        DataAccessException.class,
        () -> ownerJdbc().update("UPDATE payments SET amount=1 WHERE organization_id=?", org));
  }

  @Test
  void crashBeforeNetworkRecoversByAuthoritativeQueryThenSubmitsTheSameOperation()
      throws Exception {
    var payment = create(command("before-network", "100"));
    var first = claim();
    assertThrows(Crash.class, () -> runner(Boundary.AFTER_PREPARE).run(first));
    var operationKey =
        ownerJdbc()
            .queryForObject(
                "SELECT provider_operation_id FROM provider_attempts WHERE platform_entity_id=?",
                UUID.class,
                entity);
    expire(first);
    runner().run(claim()); // authoritative NOT_EXECUTED; no submission yet
    assertEquals(0, external.submissions.get());
    assertEquals(1, external.queries.get());
    due();
    runner().run(claim());
    assertEquals(Set.of(operationKey), external.accepted.keySet());
    finishAccounting(payment);
    assertEquals(1, external.accepted.size());
  }

  @Test
  void crashAfterPspSuccessBeforeLocalCommitQueriesInsteadOfChargingAgain() throws Exception {
    var payment = create(command("lost-commit", "100"));
    var first = claim();
    assertThrows(Crash.class, () -> runner(Boundary.AFTER_PROVIDER).run(first));
    assertEquals("CREATED", status(payment).state());
    assertEquals(1, external.accepted.size());
    expire(first);
    runner().run(claim());
    assertEquals(1, external.submissions.get());
    assertEquals(1, external.queries.get());
    finishAccounting(payment);
    assertEquals(1, count("ledger_journals"));
    assertEquals(2, countEntries());
  }

  @Test
  void crashAfterResultCommitCannotReenterProviderDispatch() throws Exception {
    var payment = create(command("after-result", "100"));
    assertThrows(Crash.class, () -> runner(Boundary.AFTER_RESULT).run(claim()));
    assertEquals("SUCCEEDED", status(payment).state());
    finishAccounting(payment);
    assertEquals(1, external.submissions.get());
    assertEquals(0, external.queries.get());
  }

  @Test
  void crashAfterJournalCommitBeforeAcknowledgementOnlyAcknowledgesOnRecovery() throws Exception {
    var payment = create(command("lost-ack", "100"));
    runner().run(claim());
    due();
    var accounting = claim();
    assertThrows(Crash.class, () -> runner(Boundary.AFTER_POSTING).run(accounting));
    assertEquals("POSTED", status(payment).accountingStatus());
    assertEquals(1, count("ledger_journals"));
    expire(accounting);
    runner().run(claim());
    assertEquals(1, count("ledger_journals"));
    assertEquals(1, external.submissions.get());
    assertEquals(0, external.queries.get());
    assertEquals(
        "DONE",
        ownerJdbc()
            .queryForObject(
                "SELECT status FROM worker_tasks WHERE id=?", String.class, accounting.taskId()));
  }

  @Test
  void temporaryPostingLockRecoversWithoutFlaggingAnAccountingException() throws Exception {
    var payment = create(command("posting-lock", "100"));
    runner().run(claim());
    due();
    var accounting = claim();
    assertFalse(accounting.toString().contains(accounting.token().toString()));
    var store = Mockito.mock(ExecutionStore.class, AdditionalAnswers.delegatesTo(repository));
    Mockito.doThrow(new CannotAcquireLockException("Book busy")).when(store).post(accounting);
    var before = status(payment).accountingStatus();
    assertThrows(
        CannotAcquireLockException.class,
        () -> new ExecutionRunner(store, tx, external).run(accounting));
    assertEquals(before, status(payment).accountingStatus());
    expire(accounting);
    finishAccounting(payment);
    assertEquals(1, external.submissions.get());
  }

  @Test
  void postingFailureIsRecoverableAndNeverRepeatsPsp() throws Exception {
    var payment = create(command("posting-failure", "100"));
    ownerJdbc().update("DELETE FROM books WHERE id=?", book);
    runner().run(claim());
    due();
    runner().run(claim());
    assertEquals("SUCCEEDED", status(payment).state());
    assertEquals("EXCEPTION", status(payment).accountingStatus());
    assertEquals(0, count("ledger_journals"));
    assertEquals(1, external.submissions.get());
    ownerJdbc()
        .update(
            "INSERT INTO books(id,platform_entity_id,environment,currency) VALUES(?,?,'SANDBOX','USD')",
            book,
            entity);
    due();
    runner().run(claim());
    assertEquals("POSTED", status(payment).accountingStatus());
    assertEquals(1, external.submissions.get());
  }

  @Test
  void timeoutAfterAcceptanceAndThrownTransportErrorsStayUnknownUntilQueried() throws Exception {
    external.mode = ExternalProvider.Mode.LOST_REPLY;
    var payment = create(command("timeout", "100"));
    var lease = claim();
    var jdbc = ownerJdbc();
    var before = jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class);
    runner().run(lease);
    assertEquals(
        Boolean.TRUE,
        jdbc.queryForObject(
            "SELECT next_attempt_at BETWEEN ?::timestamptz + interval '6 seconds' AND clock_timestamp() + interval '10 seconds' FROM worker_tasks WHERE id=?",
            Boolean.class,
            before,
            lease.taskId()));
    assertEquals("UNKNOWN", status(payment).state());
    assertEquals(0, count("ledger_journals"));
    due();
    runner().run(claim());
    finishAccounting(payment);
    assertEquals(1, external.submissions.get());
    assertEquals(1, external.queries.get());
  }

  @Test
  void providerRetryDelayStaysBoundedAtHighAttemptCounts() {
    assertEquals(
        Boolean.TRUE,
        ownerJdbc()
            .queryForObject(
                "SELECT bool_and(provider_retry_delay(attempts) BETWEEN interval '296 seconds' AND interval '300 seconds') FROM (VALUES (59),(60),(2147483647)) AS sample(attempts)",
                Boolean.class));
  }

  @Test
  void concurrentQueueClaimsShareAccountCapacityAndCanReclaimExpiredLease() throws Exception {
    for (int i = 0; i < 6; i++) create(command("capacity-" + i, "100"));
    var leases = new ArrayList<WorkerLease>();
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(6)) {
      var claims = new ArrayList<Future<Optional<WorkerLease>>>();
      for (int i = 0; i < 6; i++) {
        boolean merchant = i % 2 == 0;
        claims.add(
            pool.submit(
                () -> {
                  assertTrue(start.await(5, TimeUnit.SECONDS));
                  return merchant
                      ? queue.claimMerchant(service, 60)
                      : queue.claim(service, "SAGA", 60);
                }));
      }
      start.countDown();
      for (var claim : claims) claim.get(10, TimeUnit.SECONDS).ifPresent(leases::add);
    }
    assertTrue(leases.size() <= 4);
    while (leases.size() < 4) leases.add(claim());
    assertEquals(4, leases.stream().map(WorkerLease::taskId).distinct().count());
    assertTrue(queue.claimMerchant(service, 60).isEmpty());
    assertTrue(queue.claim(service, "SAGA", 60).isEmpty());

    var expired = leases.getFirst();
    ownerJdbc()
        .update(
            "UPDATE worker_tasks SET lease_until=clock_timestamp()-interval '1 second',next_attempt_at=clock_timestamp()-interval '1 day' WHERE id=?",
            expired.taskId());
    var replacement = queue.claimMerchant(service, 60).orElseThrow();
    assertEquals(expired.taskId(), replacement.taskId());
    assertEquals(expired.fence() + 1, replacement.fence());
    assertTrue(queue.claim(service, "SAGA", 60).isEmpty());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void saturatedProviderAccountDoesNotBlockAnotherAccount(boolean exhaustRateQuota)
      throws Exception {
    for (int i = 0; i < 5; i++) create(command("busy-account-" + i, "100"));
    var connection = additionalCardBinding(org);
    var jdbc = ownerJdbc();
    var availablePayment =
        create(
            new PaymentCommand(
                connection,
                Money.parse("100", "USD"),
                "CARD",
                null,
                "free-account",
                deadline,
                5000));
    var availableOperation = status(availablePayment).operationId();
    if (exhaustRateQuota) {
      jdbc.update(
          "INSERT INTO provider_execution_rate_windows(provider_account_id,max_claims,window_seconds) VALUES(?,1,60)",
          root);
    }
    jdbc.update(
        "UPDATE worker_tasks SET next_attempt_at=clock_timestamp()-interval '1 day' WHERE service_id=? AND aggregate_id<>?",
        service,
        availableOperation);

    int expectedClaims = exhaustRateQuota ? 1 : 4;
    for (int i = 0; i < expectedClaims; i++)
      assertNotEquals(availableOperation, claim().aggregateId());
    assertEquals(availableOperation, queue.claimMerchant(service, 60).orElseThrow().aggregateId());
    assertTrue(queue.claim(service, "SAGA", 60).isEmpty());
  }

  @Test
  void tenantWithSeveralProviderAccountsLeavesCapacityForAnotherOrganization() throws Exception {
    var secondBinding = additionalCardBinding(org);
    for (int i = 0; i < 4; i++) {
      create(command("first-account-" + i, "100"));
      create(
          new PaymentCommand(
              secondBinding,
              Money.parse("100", "USD"),
              "CARD",
              null,
              "second-account-" + i,
              deadline,
              5000));
    }
    var nextTenantBinding = additionalCardBinding(otherOrg);
    var otherPayment =
        ExecutionContexts.call(
            otherTenant,
            () ->
                commands.create(
                    new PaymentCommand(
                        nextTenantBinding,
                        Money.parse("100", "USD"),
                        "CARD",
                        null,
                        "free-tenant",
                        deadline,
                        5000),
                    grant));
    var otherOperation =
        ExecutionContexts.call(otherTenant, () -> commands.status(otherPayment).orElseThrow())
            .operationId();
    ownerJdbc()
        .update(
            "UPDATE worker_tasks SET next_attempt_at=clock_timestamp()-interval '1 day' WHERE service_id=? AND aggregate_id<>?",
            service,
            otherOperation);
    for (int i = 0; i < 6; i++) assertNotEquals(otherOperation, claim().aggregateId());
    assertEquals(otherOperation, queue.claimMerchant(service, 60).orElseThrow().aggregateId());
    assertTrue(queue.claim(service, "SAGA", 60).isEmpty());
  }

  private UUID additionalCardBinding(UUID organization) {
    var account = UUID.randomUUID();
    var connection = UUID.randomUUID();
    var jdbc = ownerJdbc();
    jdbc.update(
        "INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region,status,sales_enabled) SELECT ?,platform_entity_id,environment,provider_id,sandbox_only,region,'ACTIVE',true FROM provider_accounts WHERE id=?",
        account,
        root);
    jdbc.update(
        "INSERT INTO provider_account_capabilities VALUES(?,'SANDBOX',?,'CARD','USD',true,true,true,0.01,1000000)",
        entity,
        account);
    jdbc.update(
        "INSERT INTO merchant_provider_accounts(id,organization_id,environment,platform_entity_id,provider_account_id,verification_status,sales_enabled) VALUES(?,?,'SANDBOX',?,?,'VERIFIED',true)",
        connection,
        organization,
        entity,
        account);
    jdbc.update(
        "INSERT INTO merchant_provider_capabilities VALUES(?,'SANDBOX',?,'CARD','USD',true,true,true)",
        organization,
        connection);
    return connection;
  }

  @Test
  void longPendingTransferAndExpiredDeadlineDoNotBecomeFinalFailure() throws Exception {
    external.mode = ExternalProvider.Mode.PENDING;
    var soon = Instant.now().plusSeconds(3).truncatedTo(ChronoUnit.MICROS);
    var payment =
        create(
            new PaymentCommand(
                binding,
                Money.parse("100", "USD"),
                "BANK_TRANSFER",
                null,
                "long-pending",
                soon,
                5000));
    runner().run(claim());
    // A business deadline is not a transport timeout and cannot cancel a sent bank operation.
    Thread.sleep(
        Math.max(0, java.time.Duration.between(Instant.now(), soon.plusMillis(20)).toMillis()));
    ownerJdbc()
        .update(
            "UPDATE worker_tasks SET created_at=now()-interval '1 day' WHERE service_id=?",
            service);
    due();
    runner().run(claim());
    assertEquals("PENDING", status(payment).state());
    assertTrue(status(payment).reviewRequired());
    assertEquals(1, external.submissions.get());
    assertEquals(1, external.queries.get());
  }

  @Test
  void reclaimedLeaseRejectsLateOriginalWorkerResult() throws Exception {
    var payment = create(command("fenced", "100"));
    var first = claim();
    var replacement = new AtomicReference<WorkerLease>();
    external.duringCall =
        () -> {
          expire(first);
          try {
            replacement.set(claim());
          } catch (Exception error) {
            throw new IllegalStateException(error);
          }
        };
    assertThrows(DataAccessException.class, () -> runner().run(first));
    external.duringCall = null;
    assertTrue(replacement.get().fence() > first.fence());
    runner().run(replacement.get());
    finishAccounting(payment);
    assertEquals(1, external.submissions.get());
    assertEquals(1, external.queries.get());
  }

  @Test
  void wallClockExpiryAndRevocationRejectPreparationHeartbeatAndLateCommit() throws Exception {
    create(command("authority", "100"));
    var lease = claim();
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                lease.execution(),
                () -> {
                  runtime.queryForObject("SELECT 1", Integer.class);
                  ownerJdbc()
                      .update(
                          "UPDATE worker_tasks SET lease_until=clock_timestamp() WHERE id=?",
                          lease.taskId());
                  return repository.prepare(lease);
                }));
    var next = claim();
    tx.write(
        next.execution(),
        () -> {
          repository.heartbeat(next);
          return null;
        });
    var plan = tx.write(next.execution(), () -> repository.prepare(next));
    ownerJdbc()
        .update("UPDATE service_grants SET revoked_at=now(),version=version+1 WHERE id=?", grant);
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                next.execution(),
                () -> repository.recordResult(next, plan, ProviderResult.succeeded("late"), 0)));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                next.execution(),
                () -> {
                  repository.heartbeat(next);
                  return null;
                }));
    assertTrue(queue.claim(service, "SAGA", 60).isEmpty());
  }

  @Test
  void conflictingEvidenceIsQuarantinedWithoutOverwritingReferenceAndCanBeResumed()
      throws Exception {
    var payment = create(command("conflict", "100"));
    var first = claim();
    var plan = tx.write(first.execution(), () -> repository.prepare(first));
    tx.write(
        first.execution(),
        () ->
            repository.recordResult(
                first, plan, new ProviderResult(Outcome.PENDING, "remote-original", null), 0));
    due();
    var second = claim();
    var queried = tx.write(second.execution(), () -> repository.prepare(second));
    tx.write(
        second.execution(),
        () ->
            repository.recordResult(second, queried, ProviderResult.succeeded("remote-other"), 0));
    assertTrue(status(payment).reviewRequired());
    assertEquals("PENDING", status(payment).state());
    assertEquals(
        "remote-original",
        ownerJdbc()
            .queryForObject(
                "SELECT provider_reference FROM provider_attempts WHERE platform_entity_id=?",
                String.class,
                entity));
    assertEquals(
        "DEAD",
        ownerJdbc()
            .queryForObject(
                "SELECT status FROM worker_tasks WHERE id=?", String.class, second.taskId()));
    assertThrows(
        AccessDeniedException.class,
        () -> tx.write(tenant, () -> repository.resume(plan.operationId())));
    assertTrue(tx.write(second.execution(), () -> repository.resume(plan.operationId())));
    var recovered = claim();
    assertEquals(
        ExecutionPlan.Action.QUERY,
        tx.write(recovered.execution(), () -> repository.prepare(recovered)).action());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void mismatchedAttemptIdOrVersionCannotPersistAnObservation(boolean wrongId) throws Exception {
    create(command("version", "100"));
    var lease = claim();
    var plan = tx.write(lease.execution(), () -> repository.prepare(lease));
    var stale =
        new ExecutionPlan(
            plan.action(),
            plan.operationId(),
            plan.paymentId(),
            wrongId ? UUID.randomUUID() : plan.attemptId(),
            plan.providerOperationId(),
            plan.accountId(),
            plan.adapter(),
            wrongId ? plan.attemptVersion() : plan.attemptVersion() - 1,
            plan.reference(),
            plan.amount(),
            plan.method(),
            plan.httpTimeoutMs(),
            plan.operationKind(),
            plan.originalPaymentReference(),
            plan.bindingMetadata());
    assertFalse(
        tx.write(
            lease.execution(),
            () -> repository.recordResult(lease, stale, ProviderResult.succeeded("remote"), 0)));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM provider_attempt_observations WHERE attempt_id=?",
                Long.class,
                plan.attemptId()));
    assertTrue(
        tx.write(
            lease.execution(),
            () -> repository.recordResult(lease, plan, ProviderResult.succeeded("remote"), 0)));
    assertThrows(
        DataAccessException.class,
        () ->
            ownerJdbc()
                .update(
                    "UPDATE provider_attempt_observations SET error_code='EDIT' WHERE attempt_id=?",
                    plan.attemptId()));
  }

  @Test
  void providerCallHoldsNoBusinessLocksOrJdbcTransaction() throws Exception {
    var payment = create(command("no-locks", "100"));
    external.duringCall =
        () -> {
          assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
          try (var c = owner()) {
            c.setAutoCommit(false);
            try (var statement =
                c.prepareStatement("SELECT id FROM payments WHERE id=? FOR UPDATE NOWAIT")) {
              statement.setObject(1, payment);
              assertTrue(statement.executeQuery().next());
            }
            try (var statement =
                c.prepareStatement(
                    "SELECT id FROM provider_attempts WHERE platform_entity_id=? FOR UPDATE NOWAIT")) {
              statement.setObject(1, entity);
              assertTrue(statement.executeQuery().next());
            }
            c.rollback();
          } catch (SQLException error) {
            throw new AssertionError(error);
          }
        };
    runner().run(claim());
    assertEquals("SUCCEEDED", status(payment).state());
  }

  @Test
  void disabledSalesAndSuspendedTenantStillAllowQueryAndAccountingForAcceptedObligations()
      throws Exception {
    var payment = create(command("suspended", "100"));
    var first = claim();
    assertThrows(Crash.class, () -> runner(Boundary.AFTER_PROVIDER).run(first));
    ownerJdbc()
        .update(
            "UPDATE provider_accounts SET sales_enabled=false,status='DISABLED' WHERE id=?", root);
    ownerJdbc().update("UPDATE organizations SET status='SUSPENDED' WHERE id=?", org);
    expire(first);
    runner().run(claim());
    due();
    runner().run(claim());
    assertEquals(
        "POSTED",
        ownerJdbc()
            .queryForObject(
                "SELECT accounting_status FROM payment_operations WHERE payment_id=?",
                String.class,
                payment));
    assertEquals(1, external.submissions.get());
    assertEquals(1, external.queries.get());
  }

  @Test
  void realMockGatewayUsesScopedSecretsOutsideTransactionsAndNeverClaimsFunding() throws Exception {
    var payment = create(command("real-gateway", "100"));
    new ExecutionRunner(repository, tx, realProvider).run(claim());
    due();
    new ExecutionRunner(repository, tx, realProvider).run(claim());
    assertEquals("POSTED", status(payment).accountingStatus());
    assertFalse(status(payment).fundingConfirmed());
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM audit_log WHERE subject_id=? AND action='PROVIDER_SECRETS_USED'",
                Long.class,
                root));
  }

  @Test
  void sqlAndDomainApplyTheSameNormalizedInitiationOutcomes() throws Exception {
    int n = 0;
    for (var result :
        List.of(
            ProviderResult.succeeded("remote"),
            new ProviderResult(Outcome.FINAL_DECLINE, null, "DECLINED"),
            new ProviderResult(Outcome.PENDING, null, null),
            new ProviderResult(Outcome.CUSTOMER_ACTION, null, null),
            ProviderResult.notSubmitted("NOT_SENT"),
            ProviderResult.unknown("LOST"),
            new ProviderResult(Outcome.CONFIGURATION_ERROR, null, "CONFIG"),
            new ProviderResult(Outcome.VALIDATION_REJECTED, null, "VALIDATION"))) {
      create(command("parity-" + n++, "100"));
      var lease = claim();
      var plan = tx.write(lease.execution(), () -> repository.prepare(lease));
      var domain =
          ProviderAttempt.plan(
                  plan.providerOperationId(), plan.accountId(), ProviderRequest.Operation.SALE)
              .dispatch()
              .observe(result);
      assertTrue(
          tx.write(lease.execution(), () -> repository.recordResult(lease, plan, result, 0)));
      assertEquals(
          domain.state().name(),
          ownerJdbc()
              .queryForObject(
                  "SELECT state FROM provider_attempts WHERE id=?",
                  String.class,
                  plan.attemptId()));
      ownerJdbc()
          .update(
              "UPDATE worker_tasks SET next_attempt_at=now()+interval '1 day' WHERE id=?",
              lease.taskId());
    }
  }

  @Test
  void definitiveNonSubmissionRetriesTheSameProviderKeyAndDeclineNeverRetries() throws Exception {
    external.mode = ExternalProvider.Mode.TRANSIENT;
    var payment = create(command("transient", "100"));
    runner().run(claim());
    var key =
        ownerJdbc()
            .queryForObject(
                "SELECT provider_operation_id FROM provider_attempts WHERE platform_entity_id=?",
                UUID.class,
                entity);
    assertEquals(0, external.accepted.size());
    external.mode = ExternalProvider.Mode.SUCCESS;
    due();
    runner().run(claim());
    finishAccounting(payment);
    assertEquals(Set.of(key), external.accepted.keySet());
    assertEquals(2, external.submissions.get());
    external.mode = ExternalProvider.Mode.DECLINE;
    var declined = create(command("declined", "100"));
    runner().run(claim());
    due();
    runner().run(claim());
    assertEquals("FAILED", status(declined).state());
    assertEquals("NOT_REQUIRED", status(declined).accountingStatus());
    assertEquals(3, external.submissions.get());
    assertEquals(1, external.accepted.size());
  }

  @Test
  void adapterExceptionAndActualProviderDeadlineCannotBeMisclassifiedAsDeclines() throws Exception {
    for (var mode :
        List.of(ExternalProvider.Mode.THROW_AFTER_ACCEPT, ExternalProvider.Mode.SLOW_ACCEPTED)) {
      external.mode = mode;
      var payment =
          create(
              new PaymentCommand(
                  binding, Money.parse("100", "USD"), "CARD", null, mode.name(), deadline, 100));
      runner().run(claim());
      assertEquals("UNKNOWN", status(payment).state());
      external.mode = ExternalProvider.Mode.SUCCESS;
      due();
      runner().run(claim());
      finishAccounting(payment);
    }
    assertEquals(2, external.submissions.get());
    assertEquals(2, external.accepted.size());
  }

  @Test
  void providerDeadlinePersistsUnknownEvenWhenAdapterIgnoresCancellation() throws Exception {
    var payment =
        create(
            new PaymentCommand(
                binding,
                Money.parse("100", "USD"),
                "CARD",
                null,
                "ignores-cancel",
                deadline,
                1000));
    var lease = claim();
    var accepted = new CountDownLatch(1);
    var releaseAdapter = new CompletableFuture<Void>();
    external.duringCall =
        () -> {
          accepted.countDown();
          releaseAdapter.join();
        };

    try (var worker = Executors.newSingleThreadExecutor()) {
      var run = worker.submit(() -> runner().run(lease));
      try {
        assertTrue(accepted.await(5, TimeUnit.SECONDS));
        run.get(10, TimeUnit.SECONDS);
        assertEquals("UNKNOWN", status(payment).state());
        assertEquals(0, count("ledger_journals"));
      } finally {
        releaseAdapter.complete(null);
      }
    }

    due();
    runner().run(claim());
    finishAccounting(payment);
    assertEquals(1, external.submissions.get());
    assertEquals(1, external.queries.get());
  }

  @Test
  void queryErrorsAndContradictoryAbsenceCannotAuthorizeAnotherSubmission() throws Exception {
    var payment = create(command("query-errors", "100"));
    var first = claim();
    var initial = tx.write(first.execution(), () -> repository.prepare(first));
    tx.write(
        first.execution(),
        () ->
            repository.recordResult(
                first, initial, new ProviderResult(Outcome.PENDING, null, null), 0));
    for (var result :
        List.of(
            ProviderResult.unknown("QUERY_TIMEOUT"),
            ProviderResult.notSubmitted("QUERY_NOT_SENT"),
            new ProviderResult(Outcome.CONFIGURATION_ERROR, null, "QUERY_CONFIG"))) {
      due();
      var lease = claim();
      var query = tx.write(lease.execution(), () -> repository.prepare(lease));
      assertEquals(ExecutionPlan.Action.QUERY, query.action());
      tx.write(lease.execution(), () -> repository.recordResult(lease, query, result, 0));
      assertEquals("UNKNOWN", status(payment).state());
    }
    due();
    var last = claim();
    var query = tx.write(last.execution(), () -> repository.prepare(last));
    tx.write(
        last.execution(),
        () ->
            repository.recordResult(
                last, query, ProviderResult.notExecuted("CONTRADICTORY_ABSENCE"), 0));
    assertTrue(status(payment).reviewRequired());
    assertEquals("UNKNOWN", status(payment).state());
    assertEquals(0, count("ledger_journals"));
  }

  @Test
  void lateGrantVersionAndMissingExecutionPermissionAreRejectedWithoutMutation() throws Exception {
    create(command("stale-grant", "100"));
    var lease = claim();
    var plan = tx.write(lease.execution(), () -> repository.prepare(lease));
    ownerJdbc().update("UPDATE service_grants SET version=version+1 WHERE id=?", grant);
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                lease.execution(),
                () -> repository.recordResult(lease, plan, ProviderResult.succeeded("late"), 0)));
    expire(lease);
    var fresh = claim();
    ownerJdbc()
        .update(
            "UPDATE service_grants SET permissions=array_remove(permissions,'platform:payment:execute') WHERE id=?",
            grant);
    assertThrows(
        DataAccessException.class,
        () -> tx.write(fresh.execution(), () -> repository.prepare(fresh)));
    assertEquals(0, count("ledger_journals"));
  }

  @Test
  void statusKillSwitchPreservesUncertaintyAndResumesWithAQuery() throws Exception {
    external.mode = ExternalProvider.Mode.LOST_REPLY;
    var payment = create(command("status-disabled", "100"));
    runner().run(claim());
    ownerJdbc().update("UPDATE provider_accounts SET status_enabled=false WHERE id=?", root);
    due();
    runner().run(claim());
    assertEquals("UNKNOWN", status(payment).state());
    assertTrue(status(payment).reviewRequired());
    assertEquals(0, external.queries.get());
    assertEquals(1, external.submissions.get());
    ownerJdbc().update("UPDATE provider_accounts SET status_enabled=true WHERE id=?", root);
    due();
    runner().run(claim());
    finishAccounting(payment);
    assertEquals(1, external.submissions.get());
    assertEquals(1, external.queries.get());
  }

  @Test
  void openCircuitDefersSubmissionsWhileQueriesAndOneRecoveryProbeCanRun() throws Exception {
    var unresolved = create(command("circuit-unresolved", "100"));
    external.mode = ExternalProvider.Mode.LOST_REPLY;
    runner().run(claimPayment(unresolved));
    assertEquals("UNKNOWN", status(unresolved).state());

    var probePayment = create(command("circuit-probe", "100"));
    external.mode = ExternalProvider.Mode.TRANSIENT;
    runner().run(claimPayment(probePayment));
    runner().run(claimPayment(probePayment));
    var deferredPayment = create(command("circuit-deferred", "100"));
    var deferredLease = claimPayment(deferredPayment);
    assertEquals(
        ExecutionPlan.Action.WAIT,
        tx.write(deferredLease.execution(), () -> repository.prepare(deferredLease)).action());
    assertEquals(
        Integer.valueOf(0),
        ownerJdbc()
            .queryForObject(
                "SELECT submission_count FROM provider_attempts WHERE operation_id=?",
                Integer.class,
                deferredLease.aggregateId()));

    external.mode = ExternalProvider.Mode.SUCCESS;
    runner().run(claimPayment(unresolved));
    assertEquals("SUCCEEDED", status(unresolved).state());
    assertEquals(1, external.queries.get());

    ownerJdbc()
        .update(
            "UPDATE provider_execution_circuits SET open_until=clock_timestamp()-interval '1 second' WHERE provider_account_id=?",
            root);
    var probe = claimPayment(probePayment);
    var plan = tx.write(probe.execution(), () -> repository.prepare(probe));
    assertEquals(ExecutionPlan.Action.SUBMIT, plan.action());
    var competing = claimPayment(deferredPayment);
    assertEquals(
        ExecutionPlan.Action.WAIT,
        tx.write(competing.execution(), () -> repository.prepare(competing)).action());

    assertTrue(
        tx.write(
            probe.execution(),
            () ->
                repository.recordResult(
                    probe, plan, new ProviderResult(Outcome.FINAL_DECLINE, null, "DECLINED"), 0)));
    runner().run(claimPayment(deferredPayment));
    assertEquals("SUCCEEDED", status(deferredPayment).state());
  }

  @Test
  void submissionBudgetIsBoundedWithoutCallingAPreSubmissionFailureADecline() throws Exception {
    external.mode = ExternalProvider.Mode.TRANSIENT;
    var payment = create(command("retry-budget", "100"));
    for (int i = 0; i < 5; i++) {
      ownerJdbc()
          .update(
              "UPDATE provider_execution_circuits SET open_until=clock_timestamp()-interval '1 second' WHERE provider_account_id=? AND open_until IS NOT NULL",
              root);
      due();
      runner().run(claim());
    }
    due();
    runner().run(claim());
    assertEquals(5, external.submissions.get());
    assertEquals(0, external.accepted.size());
    assertEquals("FAILED", status(payment).state());
    assertEquals("NOT_REQUIRED", status(payment).accountingStatus());
    assertEquals(
        "SUBMISSION_RETRY_EXHAUSTED",
        ownerJdbc()
            .queryForObject(
                "SELECT last_error_code FROM payment_operations WHERE payment_id=?",
                String.class,
                payment));
    assertEquals(0, count("ledger_journals"));
  }

  @Test
  void newSalesAreRecheckedBeforeNetworkAndCancellationHasAtomicEvidence() throws Exception {
    var payment = create(command("disabled-before-send", "100"));
    ownerJdbc()
        .update("UPDATE merchant_provider_accounts SET sales_enabled=false WHERE id=?", binding);
    runner().run(claim());
    assertEquals("CANCELLED", status(payment).state());
    assertEquals(0, external.submissions.get());
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id=? AND event_type='PAYMENT_SUBMISSION_CLOSED'",
                Long.class,
                status(payment).operationId()));
  }

  @Test
  void platformAdminCannotExecuteOrRecoverByClaimingServicePermissions() throws Exception {
    create(command("no-admin-bypass", "100"));
    var lease = claim();
    ownerJdbc()
        .update("INSERT INTO platform_user_roles(user_id,role) VALUES(?,'PLATFORM_ADMIN')", user);
    var administrator =
        new ExecutionContext(
            Scope.PLATFORM,
            Actor.USER,
            user,
            user + "@execution.example",
            0,
            null,
            entity,
            Environment.SANDBOX,
            lease.permissions(),
            0,
            "no-admin-bypass",
            null,
            null,
            null,
            null,
            Instant.now());
    assertThrows(
        DataAccessException.class, () -> tx.write(administrator, () -> repository.prepare(lease)));
    assertThrows(
        DataAccessException.class,
        () -> tx.write(administrator, () -> repository.resume(lease.aggregateId())));
    assertEquals(0, external.submissions.get());
  }

  @Test
  void expiryWhileWaitingForTheLedgerBookRollsBackTheJournalAndAllowsFreshRecovery()
      throws Exception {
    var payment = create(command("expiry-during-posting", "100"));
    runner().run(claim());
    due();
    var lease = queue.claim(service, "SAGA", 1).orElseThrow();
    var context = lease.execution();
    var ds = new RlsDataSource(new DriverManagerDataSource(database, "app_user", runtimePassword));
    var isolatedTx = new ExecutionTransactions(new DataSourceTransactionManager(ds));
    var isolatedRepository = new PaymentExecutionRepository(new JdbcTemplate(ds));
    try (var blocker = owner()) {
      var pool = Executors.newSingleThreadExecutor();
      try {
        blocker.setAutoCommit(false);
        try (var statement =
            blocker.prepareStatement("SELECT id FROM books WHERE id=? FOR UPDATE")) {
          statement.setObject(1, book);
          assertTrue(statement.executeQuery().next());
        }
        var started = new CountDownLatch(1);
        var result =
            pool.submit(
                () -> {
                  started.countDown();
                  return isolatedTx.write(context, () -> isolatedRepository.post(lease));
                });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        Thread.sleep(1100);
        blocker.commit();
        var failure =
            assertThrows(
                java.util.concurrent.ExecutionException.class,
                () -> result.get(20, TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof DataAccessException);
      } finally {
        blocker.rollback();
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
      }
    }
    assertEquals(0, count("ledger_journals"));
    assertEquals("POSTING_REQUIRED", status(payment).accountingStatus());
    runner().run(claim());
    assertEquals("POSTED", status(payment).accountingStatus());
    assertEquals(1, external.submissions.get());
  }

  private PaymentCommand command(String key, String amount) {
    return new PaymentCommand(
        binding, Money.parse(amount, "USD"), "CARD", "merchant-" + key, key, deadline, 5000);
  }

  private UUID create(PaymentCommand command) {
    return ExecutionContexts.call(tenant, () -> commands.create(command, grant));
  }

  private PaymentExecutionRepository.Status status(UUID payment) {
    return ExecutionContexts.call(tenant, () -> commands.status(payment).orElseThrow());
  }

  private WorkerLease claim() throws Exception {
    return queue.claim(service, "SAGA", 60).orElseThrow();
  }

  private WorkerLease claimPayment(UUID payment) throws Exception {
    var operation = status(payment).operationId();
    ownerJdbc()
        .update(
            "UPDATE worker_tasks SET next_attempt_at=CASE WHEN aggregate_id=? THEN clock_timestamp()-interval '1 second' ELSE clock_timestamp()+interval '1 day' END WHERE service_id=?",
            operation,
            service);
    var lease = claim();
    assertEquals(operation, lease.aggregateId());
    return lease;
  }

  private void due() {
    ownerJdbc()
        .update(
            "UPDATE worker_tasks SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE service_id=?",
            service);
  }

  private void expire(WorkerLease lease) {
    ownerJdbc()
        .update(
            "UPDATE worker_tasks SET lease_until=clock_timestamp()-interval '1 second' WHERE id=?",
            lease.taskId());
    due();
  }

  private ExecutionRunner runner() {
    return new ExecutionRunner(repository, tx, external);
  }

  private ExecutionRunner runner(Boundary crashAt) {
    return new ExecutionRunner(
        repository,
        tx,
        external,
        b -> {
          if (b == crashAt) throw new Crash();
        });
  }

  private void finishAccounting(UUID payment) throws Exception {
    due();
    runner().run(claim());
    assertEquals("POSTED", status(payment).accountingStatus());
  }

  private long count(String table) {
    // Fixed test-only identifiers; never external input. Tenant receipts/audit/outbox use explicit
    // attribution.
    String column =
        List.of("payments", "payment_command_receipts").contains(table)
            ? "organization_id"
            : "platform_entity_id";
    if (table.equals("outbox_events") || table.equals("audit_log"))
      return ownerJdbc()
          .queryForObject(
              "SELECT count(*) FROM " + table + " WHERE organization_id=? OR platform_entity_id=?",
              Long.class,
              org,
              entity);
    return ownerJdbc()
        .queryForObject(
            "SELECT count(*) FROM " + table + " WHERE " + column + "=?",
            Long.class,
            column.equals("organization_id") ? org : entity);
  }

  private long countEntries() {
    return ownerJdbc()
        .queryForObject(
            "SELECT count(*) FROM ledger_entries WHERE platform_entity_id=?", Long.class, entity);
  }

  private ExecutionContext tenant(UUID organization, Environment env) {
    return new ExecutionContext(
        Scope.ORGANIZATION,
        Actor.USER,
        user,
        user + "@execution.example",
        0,
        organization,
        null,
        env,
        OrganizationRole.OWNER.permissions(env),
        0,
        "payment-execution-" + org,
        null,
        null,
        null,
        null,
        Instant.now());
  }

  private JdbcTemplate ownerJdbc() {
    return new JdbcTemplate(new DriverManagerDataSource(database, ownerUser, ownerPassword));
  }

  private ExecutionContext platformUser(UUID actor, String role, String permission) {
    ownerJdbc().update("INSERT INTO platform_user_roles(user_id,role) VALUES(?,?)", actor, role);
    return new ExecutionContext(
        Scope.PLATFORM,
        Actor.USER,
        actor,
        actor + "@execution.example",
        0,
        null,
        entity,
        Environment.SANDBOX,
        Set.of(permission),
        0,
        UUID.randomUUID().toString(),
        null,
        null,
        null,
        null,
        Instant.now());
  }

  private Connection owner() throws SQLException {
    return DriverManager.getConnection(database, ownerUser, ownerPassword);
  }

  private static void sql(Connection c, String query, Object... args) throws SQLException {
    try (var statement = c.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      statement.executeUpdate();
    }
  }

  private static final class Crash extends Error {}

  /**
   * Separate remote state survives runner replacement; no real PSP or production simulator claim.
   */
  private static final class ExternalProvider extends ProviderExecution {
    enum Mode {
      SUCCESS,
      LOST_REPLY,
      PENDING,
      TRANSIENT,
      DECLINE,
      THROW_AFTER_ACCEPT,
      SLOW_ACCEPTED
    }

    volatile Mode mode = Mode.SUCCESS;
    volatile Runnable duringCall;
    final Map<UUID, String> accepted = new ConcurrentHashMap<>();
    final AtomicInteger submissions = new AtomicInteger(), queries = new AtomicInteger();

    ExternalProvider() {
      super(null, null);
    }

    @Override
    public ProviderResult execute(
        UUID account, String adapter, ProviderRequest request, boolean query) {
      assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
      if (query) {
        queries.incrementAndGet();
        if (mode == Mode.PENDING) return new ProviderResult(Outcome.PENDING, null, null);
        var remote = accepted.get(request.operationId());
        return remote == null
            ? ProviderResult.notExecuted("AUTHORITATIVE_ABSENCE")
            : ProviderResult.succeeded(remote);
      }
      submissions.incrementAndGet();
      if (mode == Mode.PENDING) return new ProviderResult(Outcome.PENDING, null, null);
      if (mode == Mode.TRANSIENT) return ProviderResult.notSubmitted("NOT_SENT");
      if (mode == Mode.DECLINE) return new ProviderResult(Outcome.FINAL_DECLINE, null, "DECLINED");
      var remote = accepted.computeIfAbsent(request.operationId(), id -> "external-" + id);
      if (duringCall != null) duringCall.run();
      if (mode == Mode.THROW_AFTER_ACCEPT)
        throw new IllegalStateException("transport includes sensitive text; must not be persisted");
      if (mode == Mode.SLOW_ACCEPTED) {
        try {
          new CountDownLatch(1).await(10, TimeUnit.SECONDS);
        } catch (InterruptedException cancelled) {
          Thread.currentThread().interrupt();
        }
      }
      return mode == Mode.LOST_REPLY
          ? ProviderResult.unknown("LOST_RESPONSE")
          : ProviderResult.succeeded(remote);
    }
  }
}
