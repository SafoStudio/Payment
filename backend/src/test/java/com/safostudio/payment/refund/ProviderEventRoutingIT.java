package com.safostudio.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.provider.adapter.ProviderRequest;
import com.safostudio.payment.provider.adapter.ProviderRequest.Operation;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.domain.ProviderEvent;
import com.safostudio.payment.provider.repository.ProviderInboxRepository;
import com.safostudio.payment.provider.service.ProviderExecution;
import com.safostudio.payment.provider.service.ProviderInbox;
import com.safostudio.payment.provider.service.ProviderInboxProcessor;
import com.safostudio.payment.refund.repository.RefundExecutionRepository;
import com.safostudio.payment.refund.service.RefundExecutionService;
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
import com.safostudio.payment.worker.service.ExecutionStore;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;

/** Actual fenced SALE/REFUND execution; callbacks only schedule authoritative query recovery. */
class ProviderEventRoutingIT extends RefundFixture {
  private static final String INGEST = "platform:provider_event:ingest";
  private static final String PROCESS = "platform:provider_event:process";
  @Autowired ProviderInbox inbox;
  @Autowired ProviderInboxProcessor processor;
  @Autowired RefundExecutionRepository refundStore;
  @Autowired RefundExecutionService refundService;
  ExecutionContext intake, processing;
  UUID inboxGrant;
  WorkerClaims queue;
  Remote remote;

  @BeforeEach
  void inboxFixture() {
    inboxGrant = UUID.randomUUID();
    UUID inboxService = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at) VALUES(?,'PLATFORM',?,?,'SANDBOX',?,ARRAY[?,?]::text[],now()+interval '1 hour')",
            inboxGrant,
            entity,
            entity,
            inboxService,
            INGEST,
            PROCESS);
    intake = context(inboxService, entity, Environment.SANDBOX, Set.of(INGEST), 0);
    processing = context(inboxService, entity, Environment.SANDBOX, Set.of(PROCESS), 0);
    queue = new WorkerClaims(new DriverManagerDataSource(database, "app_worker", runtimePassword));
    remote = new Remote();
  }

  @Test
  void saleCallbackIsAHintAndAuthoritativeQueryPostsOnce() throws Exception {
    var started = startSale();
    var receipt =
        receive(
            started,
            new ProviderResult(
                ProviderResult.Outcome.FINAL_DECLINE, started.reference(), "DECLINED"));
    assertEquals("ROUTED", route(receipt));
    assertEquals("QUERY_SCHEDULED", row(receipt).get("routing_result"));
    assertEquals(0, remote.queries.get());
    assertEquals(
        "PENDING",
        ExecutionContexts.call(
            tenant, () -> payments.status(started.payment()).orElseThrow().state()));
    // The normalized callback claimed decline. The authoritative PSP query proves success.
    finish(executions);
    assertEquals(1, remote.submissions.get());
    assertEquals(1, remote.queries.get());
    assertEquals(
        "SUCCEEDED",
        ExecutionContexts.call(
            tenant, () -> payments.status(started.payment()).orElseThrow().state()));
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM ledger_journals WHERE payment_id=? AND effect='CAPTURE'",
                Long.class,
                started.payment()));
    assertEquals("ROUTED", route(receipt));
    assertEquals(1, remote.queries.get());
  }

  @Test
  void refundCallbackPreservesBothHoldsUntilQueryAndAccountingCommit() throws Exception {
    var started = startRefund();
    var receipt = receive(started, ProviderResult.succeeded(started.reference()));
    assertEquals("ROUTED", route(receipt));
    amounts("0", "60", "40");
    assertEquals("PENDING", rows().getFirst().status());
    finish(refundStore);
    amounts("60", "0", "40");
    assertEquals(1, remote.submissions.get());
    assertEquals(1, remote.queries.get());
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM ledger_journals WHERE payment_id=? AND effect='DISBURSE'",
                Long.class,
                payment));
  }

  @Test
  void lateHintAfterDefinitiveAbsenceForcesQueryAndCannotSubmitAgain() throws Exception {
    UUID pending = newPayment("retryable");
    var lease = claim();
    var plan = tx.write(lease.execution(), () -> executions.prepare(lease));
    tx.write(
        lease.execution(),
        () ->
            executions.recordResult(lease, plan, ProviderResult.notSubmitted("BEFORE_ACCEPT"), 0));
    var started = started(pending, plan, lease);
    var receipt = receive(started, ProviderResult.succeeded(started.reference()));
    assertEquals("ROUTED", route(receipt));
    var attempt =
        ownerJdbc().queryForMap("SELECT * FROM provider_attempts WHERE id=?", plan.attemptId());
    assertEquals("UNKNOWN", attempt.get("state"));
    assertEquals(true, attempt.get("provider_known"));
    remote.queryResult = ProviderResult.succeeded(started.reference());
    finish(executions);
    assertEquals(0, remote.submissions.get());
    assertEquals(1, remote.queries.get());
  }

  @Test
  void lostResponseIsCorrelatedByStableKeyWithoutKnownRemoteReference() throws Exception {
    UUID pending = newPayment("lost-response");
    var lease = claim();
    var plan = tx.write(lease.execution(), () -> executions.prepare(lease));
    tx.write(
        lease.execution(),
        () -> executions.recordResult(lease, plan, ProviderResult.unknown("LOST_RESPONSE"), 0));
    var started = started(pending, plan, lease);
    assertEquals("ROUTED", route(receive(started, ProviderResult.succeeded(started.reference()))));
    remote.queryResult = ProviderResult.succeeded(started.reference());
    finish(executions);
    assertEquals(0, remote.submissions.get());
    assertEquals(1, remote.queries.get());
  }

  @Test
  void pollingLeaseCannotBeStolenAndCallbackRetriesAfterResultCommit() throws Exception {
    var started = startSale();
    var receipt = receive(started, ProviderResult.succeeded(started.reference()));
    due(started.task());
    var lease = claim();
    var token =
        ownerJdbc()
            .queryForObject(
                "SELECT lease_token FROM worker_tasks WHERE id=?", UUID.class, lease.taskId());
    assertEquals("RETRY", route(receipt));
    assertEquals("EXECUTION_BUSY", row(receipt).get("last_processing_code"));
    assertEquals(
        token,
        ownerJdbc()
            .queryForObject(
                "SELECT lease_token FROM worker_tasks WHERE id=?", UUID.class, lease.taskId()));
    runner(executions).run(lease);
    dueReceipt(receipt);
    assertEquals("ROUTED", route(receipt));
    assertEquals("ALREADY_FINAL", row(receipt).get("routing_result"));
    runner(executions).run(claim());
    assertEquals(1, remote.submissions.get());
    assertEquals(1, remote.queries.get());
  }

  @Test
  void lockedTaskDefersWithoutWaitingOnBusinessTransaction() throws Exception {
    var started = startRefund();
    var receipt = receive(started, ProviderResult.succeeded(started.reference()));
    try (var connection = owner()) {
      connection.setAutoCommit(false);
      sql(
          connection,
          "UPDATE worker_tasks SET next_attempt_at=next_attempt_at WHERE id=?",
          started.task());
      try (var executorPool = Executors.newVirtualThreadPerTaskExecutor()) {
        assertEquals("RETRY", executorPool.submit(() -> route(receipt)).get(5, TimeUnit.SECONDS));
      }
      connection.rollback();
    }
    amounts("0", "60", "40");
    dueReceipt(receipt);
    assertEquals("ROUTED", route(receipt));
  }

  @Test
  void concurrentProcessorsRouteOneReceiptOnce() throws Exception {
    var connections =
        new RlsDataSource(new DriverManagerDataSource(database, "app_user", runtimePassword));
    var concurrentProcessor =
        new ProviderInboxProcessor(
            new ExecutionTransactions(new DataSourceTransactionManager(connections)),
            new ProviderInboxRepository(new JdbcTemplate(connections)));
    var started = startSale();
    var receipt = receive(started, ProviderResult.succeeded(started.reference()));
    var gate = new CountDownLatch(1);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var results = new ArrayList<Future<String>>();
      for (int i = 0; i < 6; i++)
        results.add(
            pool.submit(
                () -> {
                  if (!gate.await(10, TimeUnit.SECONDS))
                    throw new IllegalStateException("No start");
                  return ExecutionContexts.call(
                      processing, () -> concurrentProcessor.route(receipt));
                }));
      gate.countDown();
      for (var result : results) assertEquals("ROUTED", result.get(15, TimeUnit.SECONDS));
    }
    assertEquals(1, row(receipt).get("processing_attempts"));
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM audit_log WHERE subject_id=? AND action='PROVIDER_EVENT_ROUTED'",
                Long.class,
                receipt));
  }

  @Test
  void unknownOperationIsRetriedThenQuarantinedWithoutMoneyEffects() {
    var event =
        new ProviderEvent(
            "unknown",
            "completed",
            "not-local",
            UUID.randomUUID(),
            Operation.SALE,
            ProviderResult.succeeded("not-local"));
    UUID receipt =
        ExecutionContexts.call(intake, () -> inbox.persistVerified(root, event, "a".repeat(64)));
    for (int i = 0; i < 10; i++) {
      dueReceipt(receipt);
      assertEquals(i == 9 ? "QUARANTINED" : "RETRY", route(receipt));
    }
    assertEquals("ROUTING_RETRY_EXHAUSTED", row(receipt).get("quarantine_reason"));
    assertEquals("UNKNOWN_OPERATION", row(receipt).get("last_processing_code"));
    assertTrue(ExecutionContexts.call(processing, processor::routeNext).isEmpty());
    amounts("0", "0", "100");
  }

  @Test
  void wrongKindOrAccountCannotResolveAnOriginalChargeAsARefund() throws Exception {
    var started = startSale();
    var wrongKind =
        new ProviderEvent(
            "wrong-kind",
            "refund.completed",
            started.reference(),
            started.key(),
            Operation.REFUND,
            ProviderResult.succeeded(started.reference()));
    UUID receipt =
        ExecutionContexts.call(
            intake, () -> inbox.persistVerified(root, wrongKind, "a".repeat(64)));
    assertEquals("RETRY", route(receipt));
    UUID otherRoot = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region) VALUES(?,?,'SANDBOX','10000000-0000-0000-0000-000000000002',true,'TEST')",
            otherRoot,
            entity);
    UUID wrongAccount =
        ExecutionContexts.call(
            intake,
            () ->
                inbox.persistVerified(
                    otherRoot,
                    event(started, ProviderResult.succeeded(started.reference())),
                    "a".repeat(64)));
    assertEquals("RETRY", route(wrongAccount));
    assertEquals(0, remote.queries.get());
  }

  @Test
  void referenceConflictAndContradictoryFinalOutcomeAreQuarantined() throws Exception {
    var started = startSale();
    UUID mismatch = receive(started, ProviderResult.succeeded("another-operation"));
    assertEquals("QUARANTINED", route(mismatch));
    assertEquals("REFERENCE_CONFLICT", row(mismatch).get("quarantine_reason"));
    assertEquals(
        "DEAD",
        ownerJdbc()
            .queryForObject(
                "SELECT status FROM worker_tasks WHERE id=?", String.class, started.task()));
    assertTrue(tx.write(executor, () -> executions.resume(started.operation())));
    due(started.task());
    finish(executions);
    UUID contradiction =
        receive(
            started,
            new ProviderResult(
                ProviderResult.Outcome.FINAL_DECLINE, started.reference(), "DECLINED"));
    assertEquals("QUARANTINED", route(contradiction));
    assertEquals("CONFLICTING_FINAL_OUTCOME", row(contradiction).get("quarantine_reason"));
    assertEquals(
        "SUCCEEDED",
        ExecutionContexts.call(
            tenant, () -> payments.status(started.payment()).orElseThrow().state()));
  }

  @Test
  void preSubmissionCallbackAndDeadExecutionAreNotResumed() throws Exception {
    UUID pending = newPayment("before-send");
    var data =
        ownerJdbc()
            .queryForMap(
                "SELECT a.*,t.id AS task_id FROM provider_attempts a JOIN worker_tasks t ON t.aggregate_id=a.operation_id JOIN payment_operations o ON o.id=a.operation_id WHERE o.payment_id=?",
                pending);
    var started =
        new Started(
            pending,
            (UUID) data.get("operation_id"),
            (UUID) data.get("task_id"),
            (UUID) data.get("provider_operation_id"),
            Operation.SALE,
            "unexpected");
    var receipt = receive(started, ProviderResult.succeeded(started.reference()));
    assertEquals("QUARANTINED", route(receipt));
    assertEquals("NOT_DISPATCHED", row(receipt).get("quarantine_reason"));
    assertEquals(
        "UNKNOWN",
        ownerJdbc()
            .queryForObject(
                "SELECT state FROM provider_attempts WHERE operation_id=?",
                String.class,
                started.operation()));
    assertEquals(
        "DEAD",
        ownerJdbc()
            .queryForObject(
                "SELECT status FROM worker_tasks WHERE id=?", String.class, started.task()));
    assertTrue(tx.write(executor, () -> executions.resume(started.operation())));
    runner(executions).run(claim());
    ownerJdbc().update("UPDATE worker_tasks SET status='DEAD' WHERE id=?", started.task());
    var deadReceipt =
        receive(
            started,
            new ProviderResult(ProviderResult.Outcome.PENDING, "remote-" + started.key(), null));
    assertEquals("QUARANTINED", route(deadReceipt));
    assertEquals("EXECUTION_QUARANTINED", row(deadReceipt).get("quarantine_reason"));
    assertEquals(
        "DEAD",
        ownerJdbc()
            .queryForObject(
                "SELECT status FROM worker_tasks WHERE id=?", String.class, started.task()));
  }

  @Test
  void currentProcessingGrantIsSeparateFromIntakeAndCannotBeBypassed() throws Exception {
    var started = startSale();
    var receipt = receive(started, ProviderResult.succeeded(started.reference()));
    assertThrows(
        AccessDeniedException.class,
        () -> ExecutionContexts.call(intake, () -> processor.route(receipt)));
    assertThrows(
        AccessDeniedException.class,
        () -> ExecutionContexts.call(tenant, () -> processor.route(receipt)));
    for (var wrong :
        new ExecutionContext[] {
          context(processing.actorId(), UUID.randomUUID(), Environment.SANDBOX, Set.of(PROCESS), 0),
          context(processing.actorId(), entity, Environment.LIVE, Set.of(PROCESS), 0),
          context(processing.actorId(), entity, Environment.SANDBOX, Set.of(PROCESS), 1)
        })
      assertThrows(
          DataAccessException.class,
          () -> ExecutionContexts.call(wrong, () -> processor.route(receipt)));
    assertThrows(
        IllegalStateException.class, () -> tx.write(processing, () -> processor.route(receipt)));
    ownerJdbc().update("UPDATE service_grants SET revoked_at=now() WHERE id=?", inboxGrant);
    assertThrows(DataAccessException.class, () -> route(receipt));
    assertEquals("RECEIVED", row(receipt).get("status"));
    assertEquals(0, row(receipt).get("processing_attempts"));
  }

  @Test
  void redeliveryConflictAfterRoutingPreservesTheOriginalAndNeverPostsCallbackEvidence()
      throws Exception {
    var started = startRefund();
    var original = event(started, ProviderResult.succeeded(started.reference()));
    UUID receipt =
        ExecutionContexts.call(intake, () -> inbox.persistVerified(root, original, "a".repeat(64)));
    assertEquals("ROUTED", route(receipt));
    var changed =
        new ProviderEvent(
            original.eventId(),
            original.eventType(),
            original.objectReference(),
            UUID.randomUUID(),
            original.operation(),
            original.result());
    assertEquals(
        receipt,
        ExecutionContexts.call(intake, () -> inbox.persistVerified(root, changed, "b".repeat(64))));
    assertEquals("QUARANTINED", row(receipt).get("status"));
    assertEquals("EVENT_ID_CONFLICT", row(receipt).get("quarantine_reason"));
    assertEquals(started.key(), row(receipt).get("provider_operation_id"));
    amounts("0", "60", "40");
    finish(refundStore);
    amounts("60", "0", "40");
    assertEquals(1, remote.submissions.get());
  }

  @Test
  void nextReceiptSkipsLockedRowsAndNeverConsumesAnotherPlatform() throws Exception {
    var started = startSale();
    UUID first = receive(started, ProviderResult.succeeded(started.reference()));
    UUID second = receive(started, ProviderResult.succeeded(started.reference()));
    try (var connection = owner()) {
      connection.setAutoCommit(false);
      sql(
          connection,
          "UPDATE provider_event_inbox SET next_attempt_at=next_attempt_at WHERE id=?",
          first);
      assertEquals(second, ExecutionContexts.call(processing, processor::routeNext).orElseThrow());
      assertTrue(ExecutionContexts.call(processing, processor::routeNext).isEmpty());
      connection.rollback();
    }
    assertEquals(first, ExecutionContexts.call(processing, processor::routeNext).orElseThrow());
    assertFalse(ExecutionContexts.call(processing, processor::routeNext).isPresent());
  }

  @Test
  void knownRemoteReferenceCanCorrelateWithoutAMetadataKeyAndLatePendingCannotRegressSuccess()
      throws Exception {
    var started = startSale();
    var byReference =
        new ProviderEvent(
            "reference-only",
            "completed",
            started.reference(),
            null,
            Operation.SALE,
            ProviderResult.succeeded(started.reference()));
    UUID receipt =
        ExecutionContexts.call(
            intake, () -> inbox.persistVerified(root, byReference, "a".repeat(64)));
    assertEquals("ROUTED", route(receipt));
    finish(executions);
    UUID stale =
        receive(
            started, new ProviderResult(ProviderResult.Outcome.PENDING, started.reference(), null));
    assertEquals("ROUTED", route(stale));
    assertEquals("ALREADY_FINAL", row(stale).get("routing_result"));
    assertEquals(
        "SUCCEEDED",
        ExecutionContexts.call(
            tenant, () -> payments.status(started.payment()).orElseThrow().state()));
    assertEquals(1, remote.queries.get());
  }

  @Test
  void routingRollbackLeavesReceiptAttemptAndTaskUnchanged() throws Exception {
    var started = startRefund();
    UUID receipt = receive(started, ProviderResult.succeeded(started.reference()));
    long version =
        ownerJdbc()
            .queryForObject(
                "SELECT version FROM refund_provider_attempts WHERE operation_id=?",
                Long.class,
                started.operation());
    var nextAttempt =
        ownerJdbc()
            .queryForObject(
                "SELECT next_attempt_at FROM worker_tasks WHERE id=?",
                java.sql.Timestamp.class,
                started.task());
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.write(
                processing,
                () -> {
                  assertEquals(
                      "ROUTED",
                      runtime.queryForObject(
                          "SELECT provider_event_route(?)", String.class, receipt));
                  throw new IllegalStateException("Rollback injection");
                }));
    assertEquals("RECEIVED", row(receipt).get("status"));
    assertEquals(0, row(receipt).get("processing_attempts"));
    assertEquals(
        version,
        ownerJdbc()
            .queryForObject(
                "SELECT version FROM refund_provider_attempts WHERE operation_id=?",
                Long.class,
                started.operation()));
    assertEquals(
        nextAttempt,
        ownerJdbc()
            .queryForObject(
                "SELECT next_attempt_at FROM worker_tasks WHERE id=?",
                java.sql.Timestamp.class,
                started.task()));
    amounts("0", "60", "40");
    assertEquals("ROUTED", route(receipt));
    finish(refundStore);
    amounts("60", "0", "40");
  }

  @Test
  void callbackCannotBypassStatusKillSwitchOrUsePrivateRoutingHelpers() throws Exception {
    var started = startRefund();
    UUID receipt = receive(started, ProviderResult.succeeded(started.reference()));
    ownerJdbc().update("UPDATE provider_accounts SET status_enabled=false WHERE id=?", root);
    assertEquals("ROUTED", route(receipt));
    runner(refundStore).run(claim());
    assertEquals(0, remote.queries.get());
    amounts("0", "60", "40");
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                processing,
                () ->
                    runtime.queryForObject(
                        "SELECT provider_event_defer(?,'INJECTED')", String.class, receipt)));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.read(
                processing, () -> runtime.queryForList("SELECT * FROM provider_inbox_targets")));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                processing,
                () ->
                    runtime.update(
                        "UPDATE provider_event_inbox SET status='ROUTED' WHERE id=?", receipt)));
    ownerJdbc().update("UPDATE provider_accounts SET status_enabled=true WHERE id=?", root);
    due(started.task());
    finish(refundStore);
    amounts("60", "0", "40");
    assertEquals(1, remote.submissions.get());
    assertEquals(1, remote.queries.get());
  }

  @Test
  void authorityExpiringWhileWaitingForBookRollsBackRoutingAndPreservesRefundHolds()
      throws Exception {
    var started = startRefund();
    UUID receipt = receive(started, ProviderResult.succeeded(started.reference()));
    long version =
        ownerJdbc()
            .queryForObject(
                "SELECT version FROM refund_provider_attempts WHERE operation_id=?",
                Long.class,
                started.operation());
    try (var pool = Executors.newVirtualThreadPerTaskExecutor();
        var connection = owner()) {
      connection.setAutoCommit(false);
      int blocker;
      try (var statement = connection.createStatement();
          var rows = statement.executeQuery("SELECT pg_backend_pid()")) {
        assertTrue(rows.next());
        blocker = rows.getInt(1);
      }
      sql(connection, "UPDATE books SET currency=currency WHERE id=?", book);
      ownerJdbc()
          .update(
              "UPDATE service_grants SET expires_at=clock_timestamp()+interval '5 seconds' WHERE id=?",
              inboxGrant);
      var routing = pool.submit(() -> route(receipt));
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
      boolean waiting = false;
      while (System.nanoTime() < until) {
        if (ownerJdbc()
            .queryForObject(
                "SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE ?=ANY(pg_blocking_pids(pid)))",
                Boolean.class,
                blocker)) {
          waiting = true;
          break;
        }
        Thread.sleep(20);
      }
      assertTrue(waiting, "Routing should wait on the book after locking its current grant");
      try (var statement = connection.createStatement();
          var rows = statement.executeQuery("SELECT pg_sleep(5.1)")) {
        assertTrue(rows.next());
      }
      connection.rollback();
      var failure =
          assertThrows(
              java.util.concurrent.ExecutionException.class,
              () -> routing.get(5, TimeUnit.SECONDS));
      assertTrue(failure.getCause() instanceof DataAccessException);
    }
    assertEquals("RECEIVED", row(receipt).get("status"));
    assertEquals(0, row(receipt).get("processing_attempts"));
    assertEquals(
        version,
        ownerJdbc()
            .queryForObject(
                "SELECT version FROM refund_provider_attempts WHERE operation_id=?",
                Long.class,
                started.operation()));
    amounts("0", "60", "40");
    ownerJdbc()
        .update(
            "UPDATE service_grants SET expires_at=clock_timestamp()+interval '1 hour' WHERE id=?",
            inboxGrant);
    assertEquals("ROUTED", route(receipt));
    finish(refundStore);
    amounts("60", "0", "40");
  }

  private Started startSale() throws Exception {
    UUID pending = newPayment("inbox-sale");
    var lease = claim();
    var plan = tx.write(lease.execution(), () -> executions.prepare(lease));
    var result = remote.execute(root, "mock", plan.request(Environment.SANDBOX), false);
    tx.write(lease.execution(), () -> executions.recordResult(lease, plan, result, 0));
    return started(pending, plan, lease);
  }

  private Started startRefund() throws Exception {
    UUID refund = request("inbox-refund", "60");
    approve(refund);
    ExecutionContexts.call(
        executor,
        () ->
            refundService.execute(
                refund,
                Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS),
                5000));
    var lease = claim();
    var plan = tx.write(lease.execution(), () -> refundStore.prepare(lease));
    var result = remote.execute(root, "mock", plan.request(Environment.SANDBOX), false);
    tx.write(lease.execution(), () -> refundStore.recordResult(lease, plan, result, 0));
    return started(payment, plan, lease);
  }

  private Started started(UUID paymentId, ExecutionPlan plan, WorkerLease lease) {
    return new Started(
        paymentId,
        plan.operationId(),
        lease.taskId(),
        plan.providerOperationId(),
        plan.operationKind(),
        "remote-" + plan.providerOperationId());
  }

  private record Started(
      UUID payment, UUID operation, UUID task, UUID key, Operation kind, String reference) {}

  private ProviderEvent event(Started started, ProviderResult result) {
    return new ProviderEvent(
        UUID.randomUUID().toString(),
        "provider.completed",
        started.reference(),
        started.key(),
        started.kind(),
        result);
  }

  private UUID receive(Started started, ProviderResult result) {
    return ExecutionContexts.call(
        intake, () -> inbox.persistVerified(root, event(started, result), "a".repeat(64)));
  }

  private String route(UUID receipt) {
    return ExecutionContexts.call(processing, () -> processor.route(receipt));
  }

  private Map<String, Object> row(UUID receipt) {
    return ownerJdbc().queryForMap("SELECT * FROM provider_event_inbox WHERE id=?", receipt);
  }

  private void dueReceipt(UUID receipt) {
    ownerJdbc()
        .update(
            "UPDATE provider_event_inbox SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE id=?",
            receipt);
  }

  private void due(UUID task) {
    ownerJdbc()
        .update(
            "UPDATE worker_tasks SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE id=?",
            task);
  }

  private WorkerLease claim() throws Exception {
    return queue.claim(service, "SAGA", 60).orElseThrow();
  }

  private ExecutionRunner runner(ExecutionStore store) {
    return new ExecutionRunner(store, tx, remote);
  }

  private void finish(ExecutionStore store) throws Exception {
    runner(store).run(claim());
    runner(store).run(claim());
  }

  private ExecutionContext context(
      UUID actor, UUID platform, Environment environment, Set<String> permissions, long version) {
    return new ExecutionContext(
        Scope.PLATFORM,
        Actor.SERVICE,
        actor,
        null,
        0,
        null,
        platform,
        environment,
        permissions,
        version,
        "inbox-routing",
        null,
        inboxGrant,
        null,
        null,
        null);
  }

  private static final class Remote extends ProviderExecution {
    final AtomicInteger submissions = new AtomicInteger();
    final AtomicInteger queries = new AtomicInteger();
    ProviderResult queryResult;

    Remote() {
      super(null, null);
    }

    @Override
    public ProviderResult execute(
        UUID account, String adapter, ProviderRequest request, boolean query) {
      String reference = "remote-" + request.operationId();
      if (query) {
        queries.incrementAndGet();
        return queryResult == null ? ProviderResult.succeeded(reference) : queryResult;
      }
      submissions.incrementAndGet();
      return new ProviderResult(ProviderResult.Outcome.PENDING, reference, null);
    }
  }
}
