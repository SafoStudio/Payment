package com.safostudio.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.provider.adapter.ProviderRequest;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.adapter.ProviderResult.Outcome;
import com.safostudio.payment.provider.service.ProviderExecution;
import com.safostudio.payment.refund.domain.RefundCapacity;
import com.safostudio.payment.refund.repository.RefundExecutionRepository;
import com.safostudio.payment.refund.repository.RefundRepository;
import com.safostudio.payment.refund.service.RefundExecutionService;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.rls.RlsDataSource;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.worker.domain.ExecutionPlan;
import com.safostudio.payment.worker.domain.WorkerLease;
import com.safostudio.payment.worker.repository.WorkerClaims;
import com.safostudio.payment.worker.service.ExecutionRunner;
import com.safostudio.payment.worker.service.ExecutionRunner.Boundary;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Complete REFUND provider/ledger failure-injection against payment_test, without an auto worker.
 */
class RefundExecutionIT extends RefundFixture {
  @Autowired com.safostudio.payment.treasury.service.TreasuryService treasury;
  @Autowired RefundExecutionRepository refundExecution;
  @Autowired RefundExecutionService execution;
  Instant deadline;
  RemoteRefunds remote;

  @BeforeEach
  void remoteFixture() {
    deadline = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
    remote = new RemoteRefunds();
  }

  @Test
  void completeProviderRefundsTenTwentySeventyPreserveOriginalPaymentAndFeePolicy()
      throws Exception {
    for (var amount : List.of("10", "20", "70")) {
      var refund = scheduled("refund-" + amount, amount);
      runner().run(claim());
      finish(refund);
      if (amount.equals("10"))
        assertEquals(RefundCapacity.Summary.PARTIALLY_REFUNDED, capacity().summary());
    }
    amounts("100", "0", "0");
    assertEquals(RefundCapacity.Summary.FULLY_REFUNDED, capacity().summary());
    assertEquals(3, remote.submissions.get());
    assertEquals(3, remote.accepted.size());
    assertEquals(
        List.of("10.00", "20.00", "70.00"),
        remote.requests.stream().map(r -> r.amount().toPlainString()).toList());
    assertEquals(
        "SUCCEEDED",
        ExecutionContexts.call(tenant, () -> payments.status(payment).orElseThrow().state()));
    assertEquals(
        3L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM ledger_journals WHERE payment_id=? AND effect='DISBURSE'",
                Long.class,
                payment));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM refund_requests WHERE organization_id=? AND fee_policy<>?::jsonb",
                Long.class,
                org,
                "{\"original\":\"RETAIN_ORIGINAL\",\"additional\":\"NO_ADDITIONAL_FEE\"}"));
  }

  @Test
  void executeRequiresIndependentCurrentApprovalAndAtomicallyReservesBeforeScheduling() {
    var refund = request("approval", "60");
    assertThrows(DataAccessException.class, () -> schedule(refund));
    assertThrows(
        AccessDeniedException.class,
        () -> ExecutionContexts.call(tenant, () -> execution.execute(refund, deadline, 5000)));
    approve(refund);
    var operation = schedule(refund);
    assertEquals(operation, schedule(refund));
    assertThrows(
        BusinessException.class,
        () ->
            ExecutionContexts.call(
                executor, () -> execution.execute(refund, deadline.plusSeconds(1), 5000)));
    assertEquals("RESERVED", row(refund).status());
    amounts("0", "60", "40");
    assertEquals("OPEN", tx.read(executor, () -> ledger.reservation(approval(refund)).state()));
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM worker_tasks WHERE aggregate_id=?", Long.class, operation));
    assertEquals(0, remote.submissions.get());
  }

  @Test
  void schedulingRollbackRemovesOperationTaskAttemptAndMoneyReservationTogether() {
    var refund = request("rollback-schedule", "60");
    approve(refund);
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.write(
                executor,
                () -> {
                  execution.execute(refund, deadline, 5000);
                  throw new IllegalStateException("rollback");
                }));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM refund_operations WHERE refund_id=?", Long.class, refund));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM ledger_reservations WHERE id=?",
                Long.class,
                approval(refund)));
    assertEquals("APPROVED", row(refund).status());
    amounts("0", "60", "40");
  }

  @Test
  void crashBeforeNetworkQueriesAbsenceThenSubmitsTheSameKey() throws Exception {
    var refund = scheduled("before-network", "60");
    var first = claim();
    assertThrows(Crash.class, () -> runner(Boundary.AFTER_PREPARE).run(first));
    var key = providerKey(refund);
    expire(first);
    runner().run(claim());
    assertEquals(0, remote.submissions.get());
    assertEquals(1, remote.queries.get());
    due();
    runner().run(claim());
    finish(refund);
    assertEquals(key, remote.accepted.keySet().iterator().next());
    assertEquals(1, remote.accepted.size());
    amounts("60", "0", "40");
  }

  @Test
  void crashAfterPspAcceptedBeforeCommitDoesNotRefundTwice() throws Exception {
    var refund = scheduled("after-accept", "60");
    var first = claim();
    assertThrows(Crash.class, () -> runner(Boundary.AFTER_PROVIDER).run(first));
    assertEquals("RESERVED", row(refund).status());
    amounts("0", "60", "40");
    expire(first);
    runner().run(claim());
    finish(refund);
    assertEquals(1, remote.submissions.get());
    assertEquals(1, remote.queries.get());
    assertEquals(1, remote.accepted.size());
  }

  @Test
  void crashAfterResultCommitOnlyPostsAndNeverCallsProviderAgain() throws Exception {
    var refund = scheduled("after-result", "60");
    assertThrows(Crash.class, () -> runner(Boundary.AFTER_RESULT).run(claim()));
    assertEquals("SUCCEEDED", row(refund).status());
    assertEquals("POSTING_REQUIRED", row(refund).accountingStatus());
    amounts("60", "0", "40");
    assertEquals("OPEN", tx.read(executor, () -> ledger.reservation(approval(refund)).state()));
    finish(refund);
    assertEquals(1, remote.submissions.get());
    assertEquals(0, remote.queries.get());
  }

  @Test
  void crashAfterDisburseCommitBeforeAckOnlyAcknowledges() throws Exception {
    var refund = scheduled("after-posting", "60");
    runner().run(claim());
    due();
    var second = claim();
    assertThrows(Crash.class, () -> runner(Boundary.AFTER_POSTING).run(second));
    assertEquals("POSTED", row(refund).accountingStatus());
    var journal = finalJournal(refund);
    expire(second);
    runner().run(claim());
    assertEquals(journal, finalJournal(refund));
    assertEquals(1, remote.submissions.get());
    assertEquals(0, remote.queries.get());
    assertEquals(
        "DONE",
        ownerJdbc()
            .queryForObject(
                "SELECT status FROM worker_tasks WHERE id=?", String.class, second.taskId()));
  }

  @Test
  void successWithPostingFailureKeepsMoneyHeldAndRetriesOnlyLedger() throws Exception {
    var refund = scheduled("posting-error", "60");
    remote.duringSubmit = this::revokePost;
    runner().run(claim());
    due();
    runner().run(claim());
    assertEquals("SUCCEEDED", row(refund).status());
    assertEquals("EXCEPTION", row(refund).accountingStatus());
    assertTrue(row(refund).reviewRequired());
    amounts("60", "0", "40");
    assertEquals(
        0,
        tx.read(
            executor,
            () ->
                runtime.queryForObject(
                    "SELECT count(*) FROM ledger_reservations WHERE id=?",
                    Integer.class,
                    approval(refund))));
    assertEquals(
        "OPEN",
        ownerJdbc()
            .queryForObject(
                "SELECT state FROM ledger_reservations WHERE id=?",
                String.class,
                approval(refund)));
    restorePost();
    finish(refund);
    assertFalse(row(refund).reviewRequired());
    assertEquals(1, remote.submissions.get());
    assertEquals(0, remote.queries.get());
  }

  @Test
  void failureWithReleasePostingErrorRetainsQuotaUntilTheReleaseCommits() throws Exception {
    remote.mode = Mode.DECLINE;
    var refund = scheduled("release-error", "60");
    runner().run(claim());
    assertEquals("FAILED", row(refund).status());
    amounts("0", "60", "40");
    revokePost();
    due();
    runner().run(claim());
    assertEquals("EXCEPTION", row(refund).accountingStatus());
    amounts("0", "60", "40");
    assertThrows(DataAccessException.class, () -> request("quota-before-release", "60"));
    restorePost();
    finish(refund);
    amounts("0", "0", "100");
    assertEquals("RELEASED", tx.read(executor, () -> ledger.reservation(approval(refund)).state()));
    assertEquals(0, remote.accepted.size());
    assertEquals(1, remote.submissions.get());
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM ledger_journals WHERE reservation_id=? AND effect='RELEASE'",
                Long.class,
                approval(refund)));
  }

  @Test
  void saleAndRefundShareDispatchQuotaWithoutUsingBlockedRefundAttempt() throws Exception {
    var jdbc = ownerJdbc();
    jdbc.update(
        "UPDATE provider_execution_rate_windows SET max_claims=1,window_seconds=60,window_started_at='-infinity',claims_used=0 WHERE provider_account_id=?",
        root);
    newPayment("rate-limited-sale");
    var refundOperation = operation(scheduled("rate-limited-refund", "60"));
    var queue =
        new WorkerClaims(new DriverManagerDataSource(database, "app_worker", runtimePassword));

    assertEquals("PAYMENT_EXECUTE", queue.claimMerchant(service, 60).orElseThrow().taskType());
    assertTrue(queue.claim(service, "SAGA", 60).isEmpty());
    assertEquals(
        Integer.valueOf(0),
        jdbc.queryForObject(
            "SELECT attempts FROM worker_tasks WHERE task_type='REFUND_EXECUTE' AND aggregate_id=?",
            Integer.class,
            refundOperation));

    jdbc.update(
        "UPDATE provider_execution_rate_windows SET window_started_at=clock_timestamp()-interval '1 minute' WHERE provider_account_id=?",
        root);
    var refundLease = queue.claim(service, "SAGA", 60).orElseThrow();
    assertEquals("REFUND_EXECUTE", refundLease.taskType());
    assertEquals(refundOperation, refundLease.aggregateId());
    assertEquals(1L, refundLease.fence());
  }

  @Test
  void pendingAndUnknownNeverReleaseEitherReservationOrAllowAnotherSixty() throws Exception {
    remote.mode = Mode.PENDING;
    var refund = scheduled("pending", "60");
    var lease = claim();
    var jdbc = ownerJdbc();
    var before = jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class);
    runner().run(lease);
    assertEquals(
        Boolean.TRUE,
        jdbc.queryForObject(
            "SELECT next_attempt_at BETWEEN ?::timestamptz + interval '6 seconds' AND clock_timestamp() + interval '10 seconds' FROM worker_tasks WHERE id=?",
            Boolean.class,
            before,
            lease.taskId()));
    assertEquals("PENDING", row(refund).status());
    amounts("0", "60", "40");
    assertEquals("UNKNOWN", tx.read(executor, () -> ledger.reservation(approval(refund)).state()));
    assertThrows(DataAccessException.class, () -> request("second-sixty", "60"));
    remote.mode = Mode.QUERY_ERROR;
    due();
    runner().run(claim());
    assertEquals("PENDING", row(refund).status());
    amounts("0", "60", "40");
    remote.mode = Mode.SUCCESS;
    due();
    runner().run(claim());
    finish(refund);
    assertEquals(1, remote.submissions.get());
    amounts("60", "0", "40");
  }

  @Test
  void actualTimeoutLostResponseAndExceptionAfterAcceptAreResolvedWithStatus() throws Exception {
    int i = 0;
    for (var mode : List.of(Mode.LOST_REPLY, Mode.THROW_AFTER_ACCEPT, Mode.SLOW_ACCEPTED)) {
      remote.mode = mode;
      var refund = request("timeout-" + i++, "10");
      approve(refund);
      ExecutionContexts.call(executor, () -> execution.execute(refund, deadline, 200));
      runner().run(claim());
      assertEquals("UNKNOWN", row(refund).status());
      remote.mode = Mode.SUCCESS;
      due();
      runner().run(claim());
      finish(refund);
    }
    assertEquals(3, remote.submissions.get());
    assertEquals(3, remote.accepted.size());
    amounts("30", "0", "70");
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM refund_provider_observations WHERE error_code LIKE '%sensitive%'",
                Long.class));
  }

  @Test
  void expiredBusinessDeadlineAfterSendingStillQueriesAndRetainsFunds() throws Exception {
    remote.mode = Mode.PENDING;
    var refund = request("deadline-after-send", "60");
    approve(refund);
    var soon = Instant.now().plusSeconds(3).truncatedTo(ChronoUnit.MICROS);
    ExecutionContexts.call(executor, () -> execution.execute(refund, soon, 5000));
    runner().run(claim());
    Thread.sleep(
        Math.max(0, java.time.Duration.between(Instant.now(), soon.plusMillis(20)).toMillis()));
    due();
    runner().run(claim());
    assertEquals("PENDING", row(refund).status());
    assertTrue(row(refund).reviewRequired());
    amounts("0", "60", "40");
    assertEquals(1, remote.submissions.get());
  }

  @Test
  void staleLeaseResultIsRejectedAndFreshLeaseQueriesOriginalOperation() throws Exception {
    var refund = scheduled("stale-result", "60");
    var first = claim();
    var fresh = new AtomicReference<WorkerLease>();
    remote.duringSubmit =
        () -> {
          expire(first);
          try {
            fresh.set(claim());
          } catch (Exception error) {
            throw new IllegalStateException(error);
          }
        };
    assertThrows(DataAccessException.class, () -> runner().run(first));
    remote.duringSubmit = null;
    assertTrue(fresh.get().fence() > first.fence());
    runner().run(fresh.get());
    finish(refund);
    assertEquals(1, remote.submissions.get());
    assertEquals(1, remote.queries.get());
  }

  @Test
  void versionConflictAndRevokedWorkerAuthorityCannotPersistProviderEvidence() throws Exception {
    var refund = scheduled("grant-fence", "60");
    var lease = claim();
    var plan = tx.write(lease.execution(), () -> refundExecution.prepare(lease));
    var stale =
        new ExecutionPlan(
            plan.action(),
            plan.operationId(),
            plan.paymentId(),
            plan.attemptId(),
            plan.providerOperationId(),
            plan.accountId(),
            plan.adapter(),
            plan.attemptVersion() - 1,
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
            () -> refundExecution.recordResult(lease, stale, ProviderResult.succeeded("late"), 0)));
    ownerJdbc()
        .update("UPDATE service_grants SET revoked_at=now(),version=version+1 WHERE id=?", grant);
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                lease.execution(),
                () ->
                    refundExecution.recordResult(
                        lease, plan, ProviderResult.succeeded("late"), 0)));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                lease.execution(),
                () -> {
                  refundExecution.heartbeat(lease);
                  return null;
                }));
    assertEquals("RESERVED", row(refund).status());
    amounts("0", "60", "40");
  }

  @Test
  void authorityChangeBeforeSubmissionReleasesSafelyWithoutCallingProvider() throws Exception {
    var refund = scheduled("approver-revoked", "60");
    ownerJdbc()
        .update("DELETE FROM platform_user_roles WHERE user_id=? AND role='PLATFORM_FINANCE'", bob);
    runner().run(claim());
    assertEquals("FAILED", row(refund).status());
    assertEquals("POSTED", row(refund).accountingStatus());
    amounts("0", "0", "100");
    assertEquals(0, remote.submissions.get());
  }

  @Test
  void sourceAccountReferenceAndBindingSnapshotNeverRerouteAfterConfigurationChange()
      throws Exception {
    var refund = scheduled("original-source", "60");
    ownerJdbc()
        .update(
            "UPDATE merchant_provider_accounts SET external_merchant_ref='changed' WHERE id=?",
            binding);
    ownerJdbc()
        .update(
            "UPDATE provider_accounts SET sales_enabled=false,status='DISABLED' WHERE id=?", root);
    runner().run(claim());
    finish(refund);
    assertEquals(1, remote.accepted.size());
    assertTrue(remote.requests.getFirst().paymentReference().startsWith("mock-card-sale-"));
    assertFalse(remote.requests.getFirst().metadata().containsKey("externalMerchantRef"));
    assertNotEquals(
        remote.requests.getFirst().paymentReference(), remote.accepted.values().iterator().next());
  }

  @Test
  void alreadyReservedRefundCanStartAndFinishForSuspendedOrganization() throws Exception {
    var refund = request("suspended", "60");
    var approval = approve(refund);
    ExecutionContexts.call(executor, () -> contracts.reserve(approval));
    ownerJdbc().update("UPDATE organizations SET status='SUSPENDED' WHERE id=?", org);
    schedule(refund);
    runner().run(claim());
    due();
    runner().run(claim());
    assertEquals(
        "SUCCEEDED",
        ownerJdbc().queryForObject("SELECT status FROM refunds WHERE id=?", String.class, refund));
    assertEquals(1, remote.submissions.get());
  }

  @Test
  void queryKillSwitchAndUnknownNotFoundDoNotAuthorizeAnotherRefund() throws Exception {
    var refund = scheduled("status-disabled", "60");
    var first = claim();
    assertThrows(Crash.class, () -> runner(Boundary.AFTER_PREPARE).run(first));
    expire(first);
    remote.mode = Mode.UNRESOLVED_ABSENCE;
    ownerJdbc().update("UPDATE provider_accounts SET status_enabled=false WHERE id=?", root);
    runner().run(claim());
    assertEquals(0, remote.queries.get());
    amounts("0", "60", "40");
    ownerJdbc().update("UPDATE provider_accounts SET status_enabled=true WHERE id=?", root);
    due();
    runner().run(claim());
    assertEquals("UNKNOWN", row(refund).status());
    due();
    runner().run(claim());
    assertEquals(0, remote.submissions.get());
    amounts("0", "60", "40");
  }

  @Test
  void conflictingReferenceIsQuarantinedAndRecoveryDoesNotCreateNewOperation() throws Exception {
    remote.mode = Mode.PENDING;
    var refund = scheduled("quarantine", "60");
    runner().run(claim());
    remote.mode = Mode.CONFLICTING_REFERENCE;
    due();
    runner().run(claim());
    assertTrue(row(refund).reviewRequired());
    assertEquals("PENDING", row(refund).status());
    amounts("0", "60", "40");
    var operation = operation(refund);
    assertTrue(ExecutionContexts.call(executor, () -> execution.resume(operation)));
    remote.mode = Mode.SUCCESS;
    runner().run(claim());
    finish(refund);
    assertEquals(operation, operation(refund));
    assertEquals(1, remote.submissions.get());
  }

  @Test
  void replacementGrantResumesAccountingWithoutResubmitting() throws Exception {
    var refund = scheduled("rotate-grant", "30");
    runner().run(claim());
    var operation = operation(refund);
    ownerJdbc()
        .update(
            "UPDATE worker_tasks SET status='DEAD' WHERE task_type='REFUND_EXECUTE' AND aggregate_id=? AND current_step='ACCOUNTING'",
            operation);
    var replacement = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at) SELECT ?,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at FROM service_grants WHERE id=?",
            replacement,
            grant);
    var context =
        new ExecutionContext(
            executor.scope(),
            executor.actor(),
            service,
            null,
            0,
            null,
            entity,
            executor.environment(),
            executor.permissions(),
            0,
            "refund-recovery",
            null,
            replacement,
            null,
            null,
            null);
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(context, () -> execution.resume(operation)));
    ownerJdbc().update("UPDATE service_grants SET revoked_at=now() WHERE id=?", grant);
    assertTrue(ExecutionContexts.call(context, () -> execution.resume(operation)));
    finish(refund);
    assertEquals(1, remote.submissions.get());
    assertEquals(0, remote.queries.get());
    assertFalse(ExecutionContexts.call(context, () -> execution.resume(operation)));
  }

  @Test
  void fiveDefinitivePreSubmissionFailuresExhaustTheBudgetAndReleaseOnce() throws Exception {
    remote.mode = Mode.TRANSIENT;
    var refund = scheduled("bounded", "60");
    var key = providerKey(refund);
    var jdbc = ownerJdbc();
    for (int i = 0; i < 5; i++) {
      if (i >= 3) {
        assertEquals(
            1,
            jdbc.update(
                "UPDATE provider_execution_circuits SET open_until=clock_timestamp()-interval '1 second' WHERE provider_account_id=? AND open_until IS NOT NULL",
                root));
      }
      due();
      runner().run(claim());
    }
    due();
    runner().run(claim());
    assertEquals("FAILED", row(refund).status());
    assertEquals("POSTED", row(refund).accountingStatus());
    assertEquals(5, remote.submissions.get());
    assertEquals(0, remote.accepted.size());
    assertEquals(key, providerKey(refund));
    amounts("0", "0", "100");
  }

  @Test
  void managedRefundCannotBypassFenceThroughGenericLedgerOrRawDml() throws Exception {
    var refund = scheduled("no-bypass", "60");
    runner().run(claim());
    var event =
        ownerJdbc()
            .queryForObject(
                "SELECT result_event_id FROM refund_operations WHERE refund_id=?",
                UUID.class,
                refund);
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(executor, () -> contracts.settle(event)));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                executor,
                () -> runtime.queryForObject("SELECT refund_apply_result(?)", UUID.class, event)));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                executor,
                () -> {
                  runtime.update(
                      "UPDATE refund_provider_attempts SET provider_operation_id=gen_random_uuid()");
                  return null;
                }));
    assertThrows(
        DataAccessException.class,
        () ->
            ownerJdbc().update("UPDATE refund_operations SET amount=61 WHERE refund_id=?", refund));
    assertThrows(
        DataAccessException.class,
        () ->
            ownerJdbc()
                .update(
                    "UPDATE refund_provider_attempts SET provider_operation_id=gen_random_uuid() WHERE operation_id=?",
                    operation(refund)));
    assertEquals("POSTING_REQUIRED", row(refund).accountingStatus());
    finish(refund);
  }

  @Test
  void foreignScopeAndPlatformHumanCannotScheduleOrRecoverRefundExecution() {
    var refund = request("scope", "60");
    approve(refund);
    assertThrows(
        AccessDeniedException.class,
        () -> ExecutionContexts.call(finance, () -> execution.execute(refund, deadline, 5000)));
    var other = tenant(alice, otherOrg, OrganizationRole.OWNER, Environment.SANDBOX);
    assertThrows(
        AccessDeniedException.class,
        () -> ExecutionContexts.call(other, () -> execution.execute(refund, deadline, 5000)));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                tenant,
                () ->
                    runtime.queryForObject(
                        "SELECT refund_execute(?,?,?)",
                        UUID.class,
                        refund,
                        java.sql.Timestamp.from(deadline),
                        5000)));
    schedule(refund);
    assertEquals(
        0,
        tx.read(
            other,
            () -> runtime.queryForObject("SELECT count(*) FROM refund_operations", Integer.class)));
    assertEquals(
        0,
        tx.read(
            other,
            () ->
                runtime.queryForObject(
                    "SELECT count(*) FROM refund_provider_attempts", Integer.class)));
  }

  @Test
  void realMockRefundGatewayReceivesOriginalReferenceAndPostsOnce() throws Exception {
    var refund = scheduled("mock-end-to-end", "60");
    new ExecutionRunner(refundExecution, tx, provider).run(claim());
    due();
    new ExecutionRunner(refundExecution, tx, provider).run(claim());
    assertEquals("POSTED", row(refund).accountingStatus());
    amounts("60", "0", "40");
    var reference =
        ownerJdbc()
            .queryForObject(
                "SELECT a.provider_reference FROM refund_provider_attempts a JOIN refund_operations o ON o.id=a.operation_id WHERE o.refund_id=?",
                String.class,
                refund);
    assertTrue(reference.startsWith("mock-card-refund-"));
  }

  @Test
  void providerNetworkNeverHoldsPaymentRefundTaskOrBookLocks() throws Exception {
    var refund = scheduled("no-locks", "60");
    remote.duringSubmit =
        () -> {
          assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
          try (var c = owner()) {
            c.setAutoCommit(false);
            for (var table : List.of("payments", "refunds", "books")) {
              var id = table.equals("payments") ? payment : table.equals("refunds") ? refund : book;
              try (var statement =
                  c.prepareStatement("SELECT id FROM " + table + " WHERE id=? FOR UPDATE NOWAIT")) {
                statement.setObject(1, id);
                assertTrue(statement.executeQuery().next());
              }
            }
            c.rollback();
          } catch (SQLException failure) {
            throw new AssertionError(failure);
          }
        };
    runner().run(claim());
    assertEquals("SUCCEEDED", row(refund).status());
  }

  @Test
  void wallClockExpiryWhileWaitingForBookRollsBackDisburseThenRecovers() throws Exception {
    var refund = scheduled("expiry-post", "60");
    runner().run(claim());
    due();
    var lease =
        new WorkerClaims(new DriverManagerDataSource(database, "app_worker", runtimePassword))
            .claim(service, "SAGA", 1)
            .orElseThrow();
    var context = lease.execution();
    var ds = new RlsDataSource(new DriverManagerDataSource(database, "app_user", runtimePassword));
    var isolatedTx = new ExecutionTransactions(new DataSourceTransactionManager(ds));
    var isolated = new RefundExecutionRepository(new JdbcTemplate(ds));
    try (var blocker = owner()) {
      var pool = Executors.newSingleThreadExecutor();
      try {
        blocker.setAutoCommit(false);
        try (var s = blocker.prepareStatement("SELECT id FROM books WHERE id=? FOR UPDATE")) {
          s.setObject(1, book);
          assertTrue(s.executeQuery().next());
        }
        var started = new CountDownLatch(1);
        var result =
            pool.submit(
                () -> {
                  started.countDown();
                  return isolatedTx.write(context, () -> isolated.post(lease));
                });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        Thread.sleep(1100);
        blocker.commit();
        assertTrue(
            assertThrows(
                        java.util.concurrent.ExecutionException.class,
                        () -> result.get(20, TimeUnit.SECONDS))
                    .getCause()
                instanceof DataAccessException);
      } finally {
        blocker.rollback();
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
      }
    }
    assertEquals("POSTING_REQUIRED", row(refund).accountingStatus());
    assertEquals("OPEN", tx.read(executor, () -> ledger.reservation(approval(refund)).state()));
    finish(refund);
    assertEquals(1, remote.submissions.get());
  }

  @Test
  void expiredDeadlineBeforeAnySubmissionReleasesFundsWithoutCallingPsp() throws Exception {
    var refund = request("expired-before-send", "60");
    approve(refund);
    var soon = Instant.now().plusSeconds(2).truncatedTo(ChronoUnit.MICROS);
    ExecutionContexts.call(executor, () -> execution.execute(refund, soon, 5000));
    Thread.sleep(
        Math.max(0, java.time.Duration.between(Instant.now(), soon.plusMillis(20)).toMillis()));
    runner().run(claim());
    assertEquals("FAILED", row(refund).status());
    assertEquals("POSTED", row(refund).accountingStatus());
    assertEquals(0, remote.submissions.get());
    amounts("0", "0", "100");
  }

  @Test
  void shortLeaseIsRenewedBeforeNetworkAndDoesNotExpireDuringTheCall() throws Exception {
    var refund = scheduled("heartbeat-before-network", "60");
    var lease =
        new WorkerClaims(new DriverManagerDataSource(database, "app_worker", runtimePassword))
            .claim(service, "SAGA", 2)
            .orElseThrow();
    remote.duringSubmit =
        () -> {
          var until =
              ownerJdbc()
                  .queryForObject(
                      "SELECT lease_until FROM worker_tasks WHERE id=?",
                      java.sql.Timestamp.class,
                      lease.taskId())
                  .toInstant();
          assertTrue(until.isAfter(lease.until().plusSeconds(30)));
          try {
            Thread.sleep(2200);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
          }
        };
    runner().run(lease);
    assertEquals("SUCCEEDED", row(refund).status());
    finish(refund);
    assertEquals(1, remote.submissions.get());
  }

  @Test
  void domainRevocationAndForeignAccountAreRejectedBeforeCredentialUse() throws Exception {
    var refund = scheduled("pre-network-authority", "60");
    var lease = claim();
    var plan = tx.write(lease.execution(), () -> refundExecution.prepare(lease));
    assertThrows(
        DataAccessException.class,
        () ->
            ExecutionContexts.call(
                executor,
                () ->
                    provider.execute(
                        UUID.randomUUID(), "mock", plan.request(Environment.SANDBOX), false)));
    var usedBefore =
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM audit_log WHERE subject_id=? AND action='PROVIDER_SECRETS_USED'",
                Long.class,
                root);
    ownerJdbc()
        .update(
            "UPDATE service_grants SET permissions=array_remove(permissions,'platform:refund:execute') WHERE id=?",
            grant);
    assertThrows(
        DataAccessException.class,
        () ->
            ExecutionContexts.call(
                executor,
                () -> provider.execute(root, "mock", plan.request(Environment.SANDBOX), false)));
    assertEquals(
        usedBefore,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM audit_log WHERE subject_id=? AND action='PROVIDER_SECRETS_USED'",
                Long.class,
                root));
    assertEquals("RESERVED", row(refund).status());
    amounts("0", "60", "40");
  }

  @Test
  void pooledFundsBelongingToAnotherOrganizationCannotFundThisRefund() throws Exception {
    // Fund another org through a real SALE + funding, then pay out this org's own entire liability.
    var otherBinding = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO merchant_provider_accounts(id,organization_id,environment,platform_entity_id,provider_account_id,verification_status,sales_enabled,refunds_enabled) VALUES(?,?,'SANDBOX',?,?,'VERIFIED',true,true)",
            otherBinding,
            otherOrg,
            entity,
            root);
    ownerJdbc()
        .update(
            "INSERT INTO merchant_provider_capabilities VALUES(?,'SANDBOX',?,'CARD','USD',true,true,true)",
            otherOrg,
            otherBinding);
    var policy =
        ownerJdbc()
            .queryForObject(
                "SELECT id FROM pricing_policies WHERE platform_entity_id=?", UUID.class, entity);
    ownerJdbc()
        .update(
            "INSERT INTO fee_agreements(id,organization_id,environment,platform_entity_id,pricing_policy_id,currency,fixed_amount,percentage) VALUES(?,?,'SANDBOX',?,?,'USD',0,0)",
            UUID.randomUUID(),
            otherOrg,
            entity,
            policy);
    var other = tenant(alice, otherOrg, OrganizationRole.OWNER, Environment.SANDBOX);
    var otherPayment =
        ExecutionContexts.call(
            other,
            () ->
                payments.create(
                    new com.safostudio.payment.payment.domain.PaymentCommand(
                        otherBinding, usd("100"), "CARD", "other", "other", deadline, 5000),
                    grant));
    var saleRunner = new ExecutionRunner(executions, tx, provider);
    saleRunner.run(claim());
    saleRunner.run(claim());
    var funding = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload) VALUES(?,'ORGANIZATION',?,?,'SANDBOX','PAYMENT_FUNDING_CONFIRMED',1,'PAYMENT',?,200,'SERVICE',?,'other-funding','{}')",
            funding,
            otherOrg,
            otherOrg,
            otherPayment,
            service);
    ExecutionContexts.call(executor, () -> postings.funding(funding, usd("0")));
    var permissions = new java.util.HashSet<>(executor.permissions());
    permissions.add("platform:treasury:execute");
    ownerJdbc()
        .update(
            "UPDATE service_grants SET permissions=?::text[] WHERE id=?",
            "{" + String.join(",", permissions) + "}",
            grant);
    executor = TreasuryIT.permissions(executor, permissions);
    ownerJdbc()
        .update(
            "INSERT INTO treasury_policies(provider_account_id,currency,minimum_liquidity,maximum_payout,enabled) VALUES(?,'USD',0,100,true)",
            root);
    var destination =
        ExecutionContexts.call(
            tenant, () -> treasury.destination(binding, "mock-bank:refund-fixture", "USD"));
    ExecutionContexts.call(
        finance,
        () -> treasury.reviewDestination(destination, 1, "bank-verification-fixture", false));
    var payout =
        ExecutionContexts.call(
            tenant,
            () ->
                treasury.request(
                    binding, destination, "100", "USD", "own-payout", "Fixture payout"));
    var payoutApproval = ExecutionContexts.call(executor, () -> treasury.prepare(payout));
    var hash = tx.read(executor, () -> ledger.approval(payoutApproval).payloadHash());
    ExecutionContexts.call(finance, () -> contracts.approve(payoutApproval, hash));
    ExecutionContexts.call(executor, () -> contracts.reserve(payoutApproval));
    ExecutionContexts.call(
        executor, () -> contracts.settle(result(payoutApproval, "SUCCEEDED", 201)));
    var refund = request("no-borrowing", "10");
    approve(refund);
    assertThrows(DataAccessException.class, () -> schedule(refund));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM refund_operations WHERE refund_id=?", Long.class, refund));
    assertEquals(0, remote.submissions.get());
    assertEquals(
        "100.0000",
        ownerJdbc()
            .queryForObject(
                "SELECT ledger_balance(?,'PSP_AVAILABLE',NULL,?)::numeric(19,4)::text",
                String.class,
                book,
                root));
    assertEquals(
        "100.0000",
        ownerJdbc()
            .queryForObject(
                "SELECT ledger_balance(?,'MERCHANT_AVAILABLE',?,NULL)::numeric(19,4)::text",
                String.class,
                book,
                otherOrg));
    assertEquals(
        "0.0000",
        ownerJdbc()
            .queryForObject(
                "SELECT ledger_balance(?,'MERCHANT_AVAILABLE',?,NULL)::numeric(19,4)::text",
                String.class,
                book,
                org));
  }

  private UUID scheduled(String key, String amount) {
    var refund = request(key, amount);
    approve(refund);
    schedule(refund);
    return refund;
  }

  private UUID schedule(UUID refund) {
    return ExecutionContexts.call(executor, () -> execution.execute(refund, deadline, 5000));
  }

  private UUID approval(UUID refund) {
    return ownerJdbc()
        .queryForObject("SELECT approval_id FROM refund_requests WHERE id=?", UUID.class, refund);
  }

  private UUID operation(UUID refund) {
    return ownerJdbc()
        .queryForObject("SELECT id FROM refund_operations WHERE refund_id=?", UUID.class, refund);
  }

  private UUID providerKey(UUID refund) {
    return ownerJdbc()
        .queryForObject(
            "SELECT a.provider_operation_id FROM refund_provider_attempts a JOIN refund_operations o ON o.id=a.operation_id WHERE o.refund_id=?",
            UUID.class,
            refund);
  }

  private UUID finalJournal(UUID refund) {
    return ownerJdbc()
        .queryForObject(
            "SELECT final_journal_id FROM ledger_reservations WHERE id=?",
            UUID.class,
            approval(refund));
  }

  private RefundRepository.Refund row(UUID refund) {
    return rows().stream().filter(value -> value.id().equals(refund)).findFirst().orElseThrow();
  }

  private void finish(UUID refund) throws Exception {
    due();
    runner().run(claim());
    assertEquals(
        "POSTED",
        ownerJdbc()
            .queryForObject(
                "SELECT accounting_status FROM refunds WHERE id=?", String.class, refund));
  }

  private WorkerLease claim() throws Exception {
    return new WorkerClaims(new DriverManagerDataSource(database, "app_worker", runtimePassword))
        .claim(service, "SAGA", 60)
        .orElseThrow();
  }

  private void due() {
    ownerJdbc()
        .update(
            "UPDATE worker_tasks SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE service_id=? AND task_type='REFUND_EXECUTE'",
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
    return new ExecutionRunner(refundExecution, tx, remote);
  }

  private ExecutionRunner runner(Boundary failAt) {
    return new ExecutionRunner(
        refundExecution,
        tx,
        remote,
        point -> {
          if (point == failAt) throw new Crash();
        });
  }

  private void revokePost() {
    ownerJdbc()
        .update(
            "UPDATE service_grants SET permissions=array_remove(permissions,'platform:ledger:post') WHERE id=?",
            grant);
  }

  private void restorePost() {
    ownerJdbc()
        .update(
            "UPDATE service_grants SET permissions=array_append(permissions,'platform:ledger:post') WHERE id=?",
            grant);
  }

  private static final class Crash extends Error {}

  private enum Mode {
    SUCCESS,
    LOST_REPLY,
    PENDING,
    DECLINE,
    TRANSIENT,
    QUERY_ERROR,
    UNRESOLVED_ABSENCE,
    CONFLICTING_REFERENCE,
    THROW_AFTER_ACCEPT,
    SLOW_ACCEPTED
  }

  private final class RemoteRefunds extends ProviderExecution {
    volatile Mode mode = Mode.SUCCESS;
    volatile Runnable duringSubmit;
    final Map<UUID, String> accepted = new ConcurrentHashMap<>();
    final List<ProviderRequest> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
    final AtomicInteger submissions = new AtomicInteger(), queries = new AtomicInteger();

    RemoteRefunds() {
      super(null, null);
    }

    @Override
    public ProviderResult execute(
        UUID account, String adapter, ProviderRequest request, boolean query) {
      assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
      assertEquals(root, account);
      assertEquals(ProviderRequest.Operation.REFUND, request.operation());
      assertEquals(payment, request.paymentId());
      assertTrue(request.paymentReference().startsWith("mock-card-sale-"));
      assertEquals(binding.toString(), request.metadata().get("bindingId"));
      requests.add(request);
      if (query) {
        queries.incrementAndGet();
        if (mode == Mode.QUERY_ERROR)
          return new ProviderResult(Outcome.CONFIGURATION_ERROR, null, "QUERY_CONFIG");
        if (mode == Mode.UNRESOLVED_ABSENCE)
          return ProviderResult.unknown("NOT_FOUND_IS_NOT_PROOF");
        var reference = accepted.get(request.operationId());
        if (reference == null)
          return ProviderResult.notExecuted("AUTHORITATIVE_NO_ACCEPT_OR_LATE_EXECUTION");
        if (request.operationReference() != null)
          assertEquals(reference, request.operationReference());
        if (mode == Mode.CONFLICTING_REFERENCE)
          return ProviderResult.succeeded("conflicting-refund-reference");
        return mode == Mode.PENDING
            ? new ProviderResult(Outcome.PENDING, reference, null)
            : ProviderResult.succeeded(reference);
      }
      submissions.incrementAndGet();
      if (mode == Mode.TRANSIENT) return ProviderResult.notSubmitted("CONNECT_REFUSED");
      if (mode == Mode.DECLINE)
        return new ProviderResult(Outcome.FINAL_DECLINE, null, "REFUND_DECLINED");
      var reference = accepted.computeIfAbsent(request.operationId(), id -> "remote-refund-" + id);
      if (duringSubmit != null) duringSubmit.run();
      if (mode == Mode.THROW_AFTER_ACCEPT)
        throw new IllegalStateException("sensitive transport payload must not be saved");
      if (mode == Mode.SLOW_ACCEPTED) {
        try {
          new CountDownLatch(1).await(10, TimeUnit.SECONDS);
        } catch (InterruptedException stopped) {
          Thread.currentThread().interrupt();
        }
      }
      if (mode == Mode.LOST_REPLY) return ProviderResult.unknown("LOST_RESPONSE");
      return mode == Mode.PENDING
          ? new ProviderResult(Outcome.PENDING, reference, null)
          : ProviderResult.succeeded(reference);
    }
  }
}
