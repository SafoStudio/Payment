package com.safostudio.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.provider.service.TreasuryGateway;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.treasury.repository.TreasuryRepository;
import com.safostudio.payment.treasury.service.TreasuryService;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;

/** Real runtime-role transactions over the existing capture/funding/refund fixture. */
class TreasuryIT extends RefundFixture {
  @Autowired TreasuryService treasury;
  @Autowired TreasuryRepository treasuryStore;
  @Autowired com.safostudio.payment.refund.service.RefundExecutionService refundExecution;

  @Autowired
  com.safostudio.payment.refund.repository.RefundExecutionRepository refundExecutionStore;

  UUID destination;

  @BeforeEach
  void treasuryFixture() {
    var permissions = new HashSet<>(executor.permissions());
    permissions.addAll(
        Set.of(
            "platform:treasury:execute",
            "platform:treasury:read",
            "platform:reconciliation:read",
            "platform:provider_secret:execute",
            "platform:provider_account:read"));
    ownerJdbc()
        .update(
            "UPDATE service_grants SET permissions=?::text[] WHERE id=?",
            "{" + String.join(",", permissions) + "}",
            grant);
    executor = permissions(executor, permissions);
    var fp = new HashSet<>(finance.permissions());
    fp.add("platform:reconciliation:read");
    finance = permissions(finance, fp);
    ownerJdbc()
        .update(
            "UPDATE provider_accounts SET provider_id=(SELECT id FROM providers WHERE adapter_key='atlas-card-mock') WHERE id=?",
            root);
    ownerJdbc()
        .update(
            "INSERT INTO treasury_policies(provider_account_id,currency,minimum_liquidity,maximum_payout,enabled) VALUES(?,'USD',0,100,true)",
            root);
    destination =
        ExecutionContexts.call(
            tenant, () -> treasury.destination(binding, "mock-bank:fixture-usd", "USD"));
    ExecutionContexts.call(
        finance,
        () -> treasury.reviewDestination(destination, 1, "mock-bank-verification-123", false));
  }

  protected static ExecutionContext permissions(ExecutionContext c, Set<String> permissions) {
    return new ExecutionContext(
        c.scope(),
        c.actor(),
        c.actorId(),
        c.actorEmail(),
        c.authenticationVersion(),
        c.organizationId(),
        c.platformEntityId(),
        c.environment(),
        permissions,
        c.authorizationVersion(),
        c.correlationId(),
        c.causationId(),
        c.serviceGrantId(),
        c.automationRunId(),
        c.initiatedBy(),
        c.authenticatedAt());
  }

  UUID payout(String key, String amount) {
    return ExecutionContexts.call(
        tenant, () -> treasury.request(binding, destination, amount, "USD", key, "Payout fixture"));
  }

  UUID reservePayout(String key, String amount) {
    UUID p = payout(key, amount);
    UUID a = ExecutionContexts.call(executor, () -> treasury.prepare(p));
    String hash = tx.read(executor, () -> ledger.approval(a).payloadHash());
    ExecutionContexts.call(finance, () -> treasury.approve(p, hash));
    ExecutionContexts.call(executor, () -> treasury.reserve(p));
    return p;
  }

  TreasuryRepository.Plan dispatch(UUID payout) {
    return tx.write(executor, () -> treasuryStore.dispatch(payout));
  }

  void record(TreasuryRepository.Plan plan, String outcome, String reference) {
    assertTrue(tx.write(executor, () -> treasuryStore.recordPayout(plan, outcome, reference)));
  }

  void finish(UUID payout) {
    tx.write(executor, () -> treasuryStore.post(payout));
  }

  String state(UUID payout) {
    return ownerJdbc()
        .queryForObject("SELECT state FROM payout_requests WHERE id=?", String.class, payout);
  }

  BigDecimal balance(String kind) {
    return ownerJdbc()
        .queryForObject("SELECT ledger_balance(?,?,?,NULL)", BigDecimal.class, book, kind, org);
  }

  void due(UUID payout) {
    ownerJdbc()
        .update(
            "UPDATE payout_requests SET next_attempt_at=now()-interval '1 second',lease_until=CASE WHEN lease_token IS NOT NULL THEN now()-interval '1 second' END WHERE id=?",
            payout);
  }

  @Test
  void payoutReservesBothSourcesAndPostsExactlyOnce() {
    var p = reservePayout("pay", "60");
    assertEquals(0, balance("MERCHANT_AVAILABLE").compareTo(new BigDecimal("40")));
    var plan = dispatch(p);
    assertEquals("SUBMIT", plan.action());
    record(plan, "CONFIRMED_SUCCESS", "bank-123");
    finish(p);
    finish(p);
    assertEquals("SUCCEEDED", state(p));
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM ledger_journals WHERE reservation_id=(SELECT approval_id FROM payout_requests WHERE id=?) AND effect='DISBURSE'",
                Integer.class,
                p));
    assertEquals(0, balance("MERCHANT_PAYOUT_RESERVED").signum());
  }

  @Test
  void reservedPayoutRequiresAnActiveLeaseToRecordAnObservation() {
    var payout = reservePayout("await-dispatch", "10");
    assertFalse(
        tx.write(
            executor,
            () ->
                runtime.queryForObject(
                    "SELECT payout_record(?, NULL, 0, 'UNKNOWN', NULL)", Boolean.class, payout)));
    assertEquals("RESERVED", state(payout));
    assertEquals("SUBMIT", dispatch(payout).action());
  }

  @Test
  void lostResponseAndExpiredClaimQuerySameKeyAndKeepFunds() {
    var p = reservePayout("lost", "80");
    var first = dispatch(p);
    assertNull(dispatch(p));
    due(p);
    var second = dispatch(p);
    assertEquals("QUERY", second.action());
    assertEquals(first.payoutId(), second.payoutId());
    assertFalse(
        tx.write(executor, () -> treasuryStore.recordPayout(first, "CONFIRMED_SUCCESS", "stale")));
    record(second, "UNKNOWN", null);
    assertEquals("UNKNOWN", state(p));
    assertEquals(0, balance("MERCHANT_AVAILABLE").compareTo(new BigDecimal("20")));
    assertEquals(
        "UNKNOWN",
        ownerJdbc()
            .queryForObject(
                "SELECT state FROM ledger_reservations WHERE id=(SELECT approval_id FROM payout_requests WHERE id=?)",
                String.class,
                p));
    due(p);
    var recovered = dispatch(p);
    record(recovered, "CONFIRMED_SUCCESS", "bank-recovered");
    finish(p);
    assertEquals("SUCCEEDED", state(p));
  }

  @Test
  void declineReleasesExactlyOnceAndCancelledRequestNeverDispatches() {
    var p = reservePayout("decline", "50");
    record(dispatch(p), "FINAL_DECLINE", "bank-declined");
    finish(p);
    finish(p);
    assertEquals(0, balance("MERCHANT_AVAILABLE").compareTo(new BigDecimal("100")));
    var cancelled = payout("cancel", "30");
    assertTrue(ExecutionContexts.call(tenant, () -> treasury.cancel(cancelled)));
    assertNull(dispatch(cancelled));
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(executor, () -> treasury.prepare(cancelled)));
  }

  @Test
  void idempotencySurvivesCancellationAndConflictingMoneyFails() {
    var p = payout("permanent", "10");
    ExecutionContexts.call(tenant, () -> treasury.cancel(p));
    assertEquals(p, payout("permanent", "10"));
    assertThrows(DataAccessException.class, () -> payout("permanent", "11"));
  }

  @Test
  void tenantCannotVerifyItsDestinationOrApproveItsPayout() {
    assertThrows(
        DataAccessException.class,
        () ->
            ExecutionContexts.call(
                tenant, () -> treasury.reviewDestination(destination, 1, "self-review", false)));
    var p = payout("maker", "20");
    var a = ExecutionContexts.call(executor, () -> treasury.prepare(p));
    var makerFinance =
        permissions(
            new ExecutionContext(
                ExecutionContext.Scope.PLATFORM,
                ExecutionContext.Actor.USER,
                alice,
                alice + "@refund.example",
                0,
                null,
                entity,
                ExecutionContext.Environment.SANDBOX,
                Set.of("platform:ledger:approve"),
                0,
                "maker",
                null,
                null,
                null,
                null,
                Instant.now()),
            Set.of("platform:ledger:approve"));
    ownerJdbc()
        .update(
            "INSERT INTO platform_user_roles(user_id,role) VALUES(?,'PLATFORM_FINANCE')", alice);
    var hash = tx.read(executor, () -> ledger.approval(a).payloadHash());
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(makerFinance, () -> treasury.approve(p, hash)));
  }

  @Test
  void destinationRevocationBlocksUndispatchedApprovedPayout() {
    var p = reservePayout("revoked", "20");
    ExecutionContexts.call(
        finance, () -> treasury.reviewDestination(destination, 1, "bank-revoked", true));
    assertThrows(DataAccessException.class, () -> dispatch(p));
    assertEquals("RESERVED", state(p));
  }

  @Test
  void holdsAndLiquidityFloorsBlockReservation() {
    var hold =
        ExecutionContexts.call(
            finance, () -> treasury.hold(org, binding, "90", "USD", "Risk investigation"));
    assertNotNull(hold);
    assertThrows(DataAccessException.class, () -> reservePayout("held", "20"));
    ownerJdbc().update("UPDATE treasury_holds SET released_at=now() WHERE id=?", hold);
    ownerJdbc()
        .update(
            "UPDATE treasury_policies SET minimum_liquidity=90 WHERE provider_account_id=?", root);
    assertThrows(DataAccessException.class, () -> reservePayout("liquidity", "20"));
  }

  @Test
  void pooledAssetsDoNotGiveAnotherTenantOwnFunds() {
    var other =
        tenant(alice, otherOrg, OrganizationRole.OWNER, ExecutionContext.Environment.SANDBOX);
    assertThrows(
        DataAccessException.class,
        () ->
            ExecutionContexts.call(
                other,
                () -> treasury.request(binding, destination, "10", "USD", "foreign", "Foreign")));
    assertTrue(
        ExecutionContexts.call(
                other, () -> treasury.entries(TreasuryRepository.Resource.PAYOUTS, null))
            .items()
            .isEmpty());
    assertTrue(
        ExecutionContexts.call(
                other, () -> treasury.entries(TreasuryRepository.Resource.DESTINATIONS, null))
            .items()
            .isEmpty());
  }

  @Test
  void concurrentPayoutReservationsCannotOverspend() throws Exception {
    UUID p1 = payout("concurrent-1", "70"), p2 = payout("concurrent-2", "70");
    for (var p : List.of(p1, p2)) {
      var a = ExecutionContexts.call(executor, () -> treasury.prepare(p));
      var hash = tx.read(executor, () -> ledger.approval(a).payloadHash());
      ExecutionContexts.call(finance, () -> treasury.approve(p, hash));
    }
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var futures =
          pool.invokeAll(List.<Callable<Boolean>>of(() -> tryReserve(p1), () -> tryReserve(p2)));
      assertEquals(1, (futures.get(0).get() ? 1 : 0) + (futures.get(1).get() ? 1 : 0));
    }
  }

  private boolean tryReserve(UUID p) {
    try {
      var source =
          new com.safostudio.payment.shared.rls.RlsDataSource(
              new org.springframework.jdbc.datasource.DriverManagerDataSource(
                  database, "app_user", runtimePassword));
      var parallelTx =
          new com.safostudio.payment.shared.security.ExecutionTransactions(
              new org.springframework.jdbc.datasource.DataSourceTransactionManager(source));
      var jdbc = new org.springframework.jdbc.core.JdbcTemplate(source);
      parallelTx.write(
          executor, () -> jdbc.queryForObject("SELECT payout_reserve(?)", UUID.class, p));
      return true;
    } catch (DataAccessException rejected) {
      return false;
    }
  }

  @Test
  void concurrentPayoutAndRefundCannotSpendTheSameMerchantFunds() throws Exception {
    var refund = request("competing-refund", "60");
    var refundApproval = approve(refund);
    var payout = payout("competing-payout", "70");
    var payoutApproval = ExecutionContexts.call(executor, () -> treasury.prepare(payout));
    var hash = tx.read(executor, () -> ledger.approval(payoutApproval).payloadHash());
    ExecutionContexts.call(finance, () -> treasury.approve(payout, hash));
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var results =
          pool.invokeAll(
              List.<Callable<Boolean>>of(
                  () -> tryReserve(payout),
                  () -> {
                    var source =
                        new com.safostudio.payment.shared.rls.RlsDataSource(
                            new org.springframework.jdbc.datasource.DriverManagerDataSource(
                                database, "app_user", runtimePassword));
                    var parallelTx =
                        new com.safostudio.payment.shared.security.ExecutionTransactions(
                            new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                                source));
                    var jdbc = new org.springframework.jdbc.core.JdbcTemplate(source);
                    try {
                      parallelTx.write(
                          executor,
                          () ->
                              jdbc.queryForObject(
                                  "SELECT ledger_reserve(?)", UUID.class, refundApproval));
                      return true;
                    } catch (DataAccessException rejected) {
                      return false;
                    }
                  }));
      assertEquals(1, (results.get(0).get() ? 1 : 0) + (results.get(1).get() ? 1 : 0));
    }
    var available = balance("MERCHANT_AVAILABLE");
    assertTrue(
        available.compareTo(new BigDecimal("30")) == 0
            || available.compareTo(new BigDecimal("40")) == 0);
  }

  @Test
  void reservedCancellationReleasesWithoutProviderDispatch() {
    var p = reservePayout("cancel-reserved", "75");
    assertTrue(ExecutionContexts.call(tenant, () -> treasury.cancel(p)));
    ExecutionContexts.call(
        executor,
        () -> {
          treasury.execute(p);
          return null;
        });
    ExecutionContexts.call(
        executor,
        () -> {
          treasury.execute(p);
          return null;
        });
    assertEquals(0, balance("MERCHANT_AVAILABLE").compareTo(new BigDecimal("100")));
    assertEquals(
        0,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM payout_observations WHERE payout_id=?", Integer.class, p));
  }

  @Test
  void successfulPostPayoutRefundAdvanceIsDebtAndReservesCashAtomically() throws Exception {
    var p = reservePayout("full", "100");
    record(dispatch(p), "CONFIRMED_SUCCESS", "bank-full");
    finish(p);
    // Another merchant owns the shared PSP liquidity. The advance changes this merchant's debt,
    // while the existing source reservation still prevents spending the same cash twice.
    var originalTenant = tenant;
    var originalBinding = binding;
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
    ownerJdbc()
        .update(
            "INSERT INTO fee_agreements(id,organization_id,environment,platform_entity_id,pricing_policy_id,currency,fixed_amount,percentage) SELECT ?,?,'SANDBOX',platform_entity_id,pricing_policy_id,'USD',0,0 FROM fee_agreements WHERE organization_id=? LIMIT 1",
            UUID.randomUUID(),
            otherOrg,
            org);
    // Use the existing domain mock for the new capture, then restore the treasury adapter.
    ownerJdbc()
        .update(
            "UPDATE provider_accounts SET provider_id='10000000-0000-0000-0000-000000000002' WHERE id=?",
            root);
    tenant = tenant(alice, otherOrg, OrganizationRole.OWNER, ExecutionContext.Environment.SANDBOX);
    binding = otherBinding;
    var otherPayment = newPayment("other-funding");
    var queue =
        new com.safostudio.payment.worker.repository.WorkerClaims(
            new org.springframework.jdbc.datasource.DriverManagerDataSource(
                database, "app_worker", runtimePassword));
    var runner =
        new com.safostudio.payment.worker.service.ExecutionRunner(executions, tx, provider);
    runner.run(queue.claim(service, "SAGA", 60).orElseThrow());
    runner.run(queue.claim(service, "SAGA", 60).orElseThrow());
    var originalOrg = org;
    org = otherOrg;
    var otherEvent = event(otherPayment, "PAYMENT_FUNDING_CONFIRMED", "PAYMENT", 100);
    org = originalOrg;
    ExecutionContexts.call(executor, () -> postings.funding(otherEvent, usd("0")));
    tenant = originalTenant;
    binding = originalBinding;
    var refund = request("funded-after-payout", "30");
    approve(refund);
    var recovery =
        ExecutionContexts.call(
            tenant,
            () ->
                treasury.recovery(
                    refund, null, null, "advance-funded", "Approved post payout refund credit"));
    ExecutionContexts.call(finance, () -> treasury.approveRecovery(recovery));
    var journal = ExecutionContexts.call(executor, () -> treasury.postRecovery(recovery));
    assertEquals(journal, ExecutionContexts.call(executor, () -> treasury.postRecovery(recovery)));
    assertEquals(0, balance("MERCHANT_RECEIVABLE").compareTo(new BigDecimal("30")));
    assertEquals(0, balance("MERCHANT_AVAILABLE").signum());
    assertEquals(0, balance("MERCHANT_REFUND_RESERVED").compareTo(new BigDecimal("30")));
    ExecutionContexts.call(
        executor,
        () ->
            refundExecution.execute(
                refund,
                Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.MICROS),
                5000));
    var refundRunner =
        new com.safostudio.payment.worker.service.ExecutionRunner(
            refundExecutionStore, tx, provider);
    refundRunner.run(queue.claim(service, "SAGA", 60).orElseThrow());
    refundRunner.run(queue.claim(service, "SAGA", 60).orElseThrow());
    assertEquals(
        "SUCCEEDED",
        ownerJdbc().queryForObject("SELECT status FROM refunds WHERE id=?", String.class, refund));
    assertEquals(0, balance("MERCHANT_REFUND_RESERVED").signum());
  }

  @Test
  void revokedGrantRejectsObservationAndPosting() {
    var p = reservePayout("grant", "20");
    var plan = dispatch(p);
    ownerJdbc().update("UPDATE service_grants SET revoked_at=now() WHERE id=?", grant);
    assertThrows(DataAccessException.class, () -> record(plan, "CONFIRMED_SUCCESS", "bank-ref"));
  }

  @Test
  void reportReimportIsPermanentAndConflictingPageRollsBack() {
    var page = reportPage(UUID.randomUUID(), "100", "0", false);
    importPage(page);
    importPage(page);
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM settlement_lines WHERE report_id=?",
                Integer.class,
                page.reportId()));
    var bad =
        new TreasuryGateway.Report(
            page.reportId(),
            root,
            page.from(),
            page.until(),
            1,
            0,
            List.of(
                new TreasuryGateway.Line(
                    page.lines().getFirst().operationId(),
                    "SALE",
                    page.lines().getFirst().reference(),
                    "CONFIRMED_SUCCESS",
                    "101",
                    "USD",
                    "0",
                    "101",
                    page.lines().getFirst().occurredAt())));
    assertThrows(DataAccessException.class, () -> importPage(bad));
  }

  @Test
  void reportSeparatesOperationalAndSettlementDiscrepancies() {
    var page = reportPage(UUID.randomUUID(), "99", "0", false);
    importPage(page);
    tx.write(executor, () -> treasuryStore.finish(page.reportId()));
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM reconciliation_cases WHERE report_id=? AND category='OPERATIONAL' AND code='AMOUNT_CURRENCY_KIND_MISMATCH'",
                Integer.class,
                page.reportId()));
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(finance, () -> treasury.approveReport(page.reportId())));
  }

  @Test
  void duplicateRemoteOperationsBlockSettlementApproval() {
    var page = reportPage(UUID.randomUUID(), "100", "0", true);
    importPage(page);
    tx.write(executor, () -> treasuryStore.finish(page.reportId()));
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM reconciliation_cases WHERE report_id=? AND code='DUPLICATE_REMOTE'",
                Integer.class,
                page.reportId()));
  }

  @Test
  void exactSettlementTotalsAndPostingReuseExistingEffect() {
    var page = reportPage(UUID.randomUUID(), "100", "0", false);
    importPage(page);
    tx.write(executor, () -> treasuryStore.finish(page.reportId()));
    ExecutionContexts.call(finance, () -> treasury.approveReport(page.reportId()));
    var missing = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO reconciliation_cases(id,report_id,platform_entity_id,environment,category,code,severity,remote_operation_id) SELECT ?,report_id,?,'SANDBOX','SETTLEMENT','FUNDING_MISSING','WARNING',operation_id FROM settlement_lines WHERE report_id=?",
            missing,
            entity,
            page.reportId());
    var first = ExecutionContexts.call(executor, () -> treasury.fund(page.reportId(), 0));
    assertEquals(first, ExecutionContexts.call(executor, () -> treasury.fund(page.reportId(), 0)));
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM ledger_journals WHERE payment_id=? AND effect='FUNDING'",
                Integer.class,
                payment));
    assertEquals(
        "RESOLVED",
        ownerJdbc()
            .queryForObject(
                "SELECT state FROM reconciliation_cases WHERE id=? AND version=1",
                String.class,
                missing));
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM audit_log WHERE subject_id=? AND action='SETTLEMENT_FUNDED'",
                Integer.class,
                page.reportId()));
    var batch = ExecutionContexts.call(finance, () -> treasury.batches(page.reportId())).getFirst();
    var position =
        ExecutionContexts.call(finance, () -> treasury.positions(page.reportId())).getFirst();
    assertEquals(0, new BigDecimal(position.balanceGap()).signum());
    assertEquals(0, new BigDecimal(batch.net()).compareTo(new BigDecimal("100")));
  }

  @Test
  void captureReversalWaitsForUnreservedRequestToBeCancelled() {
    var funding = prepareJournalReversal("FUNDING");
    ExecutionContexts.call(executor, () -> contracts.reverse(funding));
    var refund = request("pending", "30");
    var capture = prepareJournalReversal("CAPTURE");
    var failure =
        assertThrows(
            DataAccessException.class,
            () -> ExecutionContexts.call(executor, () -> contracts.reverse(capture)));
    assertEquals("23514", ((java.sql.SQLException) failure.getMostSpecificCause()).getSQLState());
    amounts("0", "30", "70");
    ExecutionContexts.call(tenant, () -> refunds.cancelRequest(refund));
    ExecutionContexts.call(executor, () -> contracts.reverse(capture));
    amounts("0", "0", "0");
  }

  private UUID prepareJournalReversal(String effect) {
    var journal =
        ownerJdbc()
            .queryForObject(
                "SELECT id FROM ledger_journals WHERE payment_id=? AND effect=?",
                UUID.class,
                payment,
                effect);
    ownerJdbc()
        .update(
            "INSERT INTO platform_user_roles(user_id,role) VALUES(?,'PLATFORM_FINANCE') ON CONFLICT DO NOTHING",
            alice);
    var permissions = new HashSet<>(executor.permissions());
    permissions.add("platform:ledger:repair");
    ownerJdbc()
        .update(
            "UPDATE service_grants SET permissions=?::text[] WHERE id=?",
            "{" + String.join(",", permissions) + "}",
            grant);
    executor = permissions(executor, permissions);
    var evidence = UUID.randomUUID();
    ownerJdbc()
        .update(
            """
        INSERT INTO outbox_events(id,scope_kind,scope_id,platform_entity_id,environment,event_type,schema_version,
          aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
        VALUES(?,'PLATFORM',?,?,'SANDBOX','LEDGER_REPAIR_REQUESTED',1,'JOURNAL',?,1,'USER',?,'repair',
          '{"requestReference":"%s","reason":"Correct the original posting","authenticationVersion":0}')
        """
                .formatted(evidence),
            evidence,
            entity,
            entity,
            journal,
            alice);
    var approval = ExecutionContexts.call(executor, () -> contracts.prepare(evidence));
    var hash = tx.read(executor, () -> ledger.approval(approval).payloadHash());
    ExecutionContexts.call(finance, () -> contracts.approve(approval, hash));
    return approval;
  }

  @Test
  void settlementCannotLinkReversedFunding() {
    assertTrue(
        ExecutionContexts.call(tenant, () -> payments.status(payment).orElseThrow())
            .fundingConfirmed());
    var funding = prepareJournalReversal("FUNDING");
    ExecutionContexts.call(executor, () -> contracts.reverse(funding));
    assertFalse(
        ExecutionContexts.call(tenant, () -> payments.status(payment).orElseThrow())
            .fundingConfirmed());

    var page = reportPage(UUID.randomUUID(), "100", "0", false);
    importPage(page);
    tx.write(executor, () -> treasuryStore.finish(page.reportId()));
    ExecutionContexts.call(finance, () -> treasury.approveReport(page.reportId()));
    var failure =
        assertThrows(
            DataAccessException.class,
            () -> ExecutionContexts.call(executor, () -> treasury.fund(page.reportId(), 0)));
    assertEquals("23514", ((java.sql.SQLException) failure.getMostSpecificCause()).getSQLState());
    assertNull(
        ownerJdbc()
            .queryForObject(
                "SELECT funding_journal_id FROM settlement_lines WHERE report_id=?",
                UUID.class,
                page.reportId()));
    assertEquals(
        "OPEN",
        ownerJdbc()
            .queryForObject(
                "SELECT state FROM reconciliation_cases WHERE report_id=? AND code='FUNDING_MISSING'",
                String.class,
                page.reportId()));
  }

  @Test
  void unexpectedRemoteRefundCreatesReviewCaseWithoutMoneyMovement() {
    var now = System.currentTimeMillis() - 1000;
    var page =
        new TreasuryGateway.Report(
            UUID.randomUUID(),
            root,
            0,
            System.currentTimeMillis(),
            1,
            0,
            List.of(
                new TreasuryGateway.Line(
                    UUID.randomUUID(),
                    "REFUND",
                    "external-refund",
                    "CONFIRMED_SUCCESS",
                    "10",
                    "USD",
                    "0",
                    "10",
                    now)));
    importPage(page);
    tx.write(executor, () -> treasuryStore.finish(page.reportId()));
    assertEquals(
        1,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM reconciliation_cases WHERE report_id=? AND code='UNEXPECTED_REFUND'",
                Integer.class,
                page.reportId()));
    assertEquals(0, balance("MERCHANT_AVAILABLE").compareTo(new BigDecimal("100")));
  }

  @Test
  void postPayoutRefundCreatesExplicitReceivableAndStillReservesRealAssets() {
    var p = reservePayout("all", "100");
    record(dispatch(p), "CONFIRMED_SUCCESS", "bank-paid");
    finish(p);
    var refund = request("after-payout", "30");
    approve(refund);
    var recovery =
        ExecutionContexts.call(
            tenant,
            () ->
                treasury.recovery(
                    refund, null, null, "refund-advance", "Post payout refund advance"));
    ExecutionContexts.call(finance, () -> treasury.approveRecovery(recovery));
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(executor, () -> treasury.postRecovery(recovery)));
    // No fake asset top-up: lack of PSP cash rolls the receivable and reserve back together.
    assertEquals(0, balance("MERCHANT_RECEIVABLE").signum());
    assertEquals(
        "APPROVED",
        ownerJdbc()
            .queryForObject(
                "SELECT state FROM treasury_recoveries WHERE id=?", String.class, recovery));
  }

  @Test
  void liveTreasuryIsClosedEvenWithPermissions() {
    var live = tenant(alice, org, OrganizationRole.OWNER, ExecutionContext.Environment.LIVE);
    assertThrows(
        DataAccessException.class,
        () ->
            ExecutionContexts.call(
                live, () -> treasury.destination(binding, "mock-bank:live", "USD")));
  }

  @Test
  void assignedQueuePreparesThenWaitsForIndependentFinance() throws Exception {
    var p = payout("worker", "10");
    var queue =
        new org.springframework.jdbc.datasource.DriverManagerDataSource(
            database, "app_worker", runtimePassword);
    var work = com.safostudio.payment.treasury.service.TreasuryWorker.next(queue, service, grant);
    assertEquals(p, work.id());
    assertEquals("PREPARE", work.action());
    com.safostudio.payment.treasury.service.TreasuryWorker.perform(work, treasury);
    assertNull(com.safostudio.payment.treasury.service.TreasuryWorker.next(queue, service, grant));
    var a =
        ownerJdbc()
            .queryForObject("SELECT approval_id FROM payout_requests WHERE id=?", UUID.class, p);
    var hash = tx.read(executor, () -> ledger.approval(a).payloadHash());
    ExecutionContexts.call(finance, () -> treasury.approve(p, hash));
    var approved =
        com.safostudio.payment.treasury.service.TreasuryWorker.next(queue, service, grant);
    assertEquals("RESERVE", approved.action());
    com.safostudio.payment.treasury.service.TreasuryWorker.perform(approved, treasury);
    assertEquals("RESERVED", state(p));
  }

  @Test
  void queueCannotUseUnassignedServiceRevokedGrantOrLiveGrant() throws Exception {
    payout("scope-worker", "10");
    var queue =
        new org.springframework.jdbc.datasource.DriverManagerDataSource(
            database, "app_worker", runtimePassword);
    assertThrows(
        java.sql.SQLException.class,
        () ->
            com.safostudio.payment.treasury.service.TreasuryWorker.next(
                queue, UUID.randomUUID(), grant));
    ownerJdbc().update("UPDATE service_grants SET revoked_at=now() WHERE id=?", grant);
    assertNull(com.safostudio.payment.treasury.service.TreasuryWorker.next(queue, service, grant));
    var liveGrant = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at) VALUES(?,'PLATFORM',?,?,'LIVE',?,ARRAY['platform:treasury:execute','platform:ledger:post','platform:provider_secret:execute','platform:reconciliation:read'],now()+interval '1 hour')",
            liveGrant,
            entity,
            entity,
            service);
    assertNull(
        com.safostudio.payment.treasury.service.TreasuryWorker.next(queue, service, liveGrant));
  }

  private TreasuryGateway.Report reportPage(UUID id, String amount, String fee, boolean duplicate) {
    var line =
        ownerJdbc()
            .queryForObject(
                "SELECT a.provider_operation_id,a.provider_reference,extract(epoch FROM p.created_at)*1000 AS ms FROM provider_attempts a JOIN payment_operations p ON p.id=a.operation_id WHERE p.payment_id=?",
                (r, n) ->
                    new TreasuryGateway.Line(
                        r.getObject(1, UUID.class),
                        "SALE",
                        r.getString(2),
                        "CONFIRMED_SUCCESS",
                        amount,
                        "USD",
                        fee,
                        new BigDecimal(amount).subtract(new BigDecimal(fee)).toPlainString(),
                        r.getLong(3)),
                payment);
    return new TreasuryGateway.Report(
        id,
        root,
        0,
        System.currentTimeMillis(),
        duplicate ? 2 : 1,
        0,
        duplicate ? List.of(line, line) : List.of(line));
  }

  private void importPage(TreasuryGateway.Report page) {
    tx.write(
        executor,
        () -> {
          treasuryStore.importPage(page);
          return null;
        });
  }
}
