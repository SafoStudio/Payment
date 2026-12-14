package com.safostudio.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.refund.domain.RefundCapacity;
import com.safostudio.payment.refund.domain.RefundRequestCommand;
import com.safostudio.payment.refund.repository.RefundRepository;
import com.safostudio.payment.refund.service.RefundCommands;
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
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;

/**
 * Real runtime-role SQL for request/quota and ledger contracts, not a provider refund simulator.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "spring.config.location=classpath:application-access-test.yaml")
@ActiveProfiles("access-test")
class RefundRequestIT extends RefundFixture {
  @Test
  void requestsTenTwentySeventyHoldExactlyCapturedQuotaWithoutCallingRefundProvider() {
    request("ten", "10");
    request("twenty", "20");
    request("seventy", "70");
    amounts("0", "100", "0");
    assertEquals(RefundCapacity.Summary.NOT_REFUNDED, capacity().summary());
    assertThrows(DataAccessException.class, () -> request("excess", "0.01"));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM ledger_reservations WHERE payment_id=?",
                Long.class,
                payment));
    assertEquals(
        "SUCCEEDED",
        ExecutionContexts.call(tenant, () -> payments.status(payment).orElseThrow().state()));
  }

  @Test
  void sixConcurrentConnectionsCannotReserveTwoSixtiesAgainstOneHundred() throws Exception {
    var ds = new RlsDataSource(new DriverManagerDataSource(database, "app_user", runtimePassword));
    var concurrent =
        new RefundCommands(
            new RefundRepository(new JdbcTemplate(ds)),
            new ExecutionTransactions(new DataSourceTransactionManager(ds)));
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(6)) {
      var tasks = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
      for (int i = 0; i < 6; i++) {
        var key = "competing-" + i;
        tasks.add(
            pool.submit(
                () -> {
                  start.await();
                  try {
                    ExecutionContexts.call(tenant, () -> concurrent.request(command(key, "60")));
                    return true;
                  } catch (DataAccessException denied) {
                    return false;
                  }
                }));
      }
      start.countDown();
      int accepted = 0;
      for (var task : tasks) if (task.get(20, TimeUnit.SECONDS)) accepted++;
      assertEquals(1, accepted);
    }
    amounts("0", "60", "40");
  }

  @Test
  void replayIsPermanentAndChangedMoneyOrReasonConflicts() {
    var first = request("replay", "10");
    assertEquals(first, request("replay", "10.00"));
    assertEquals(
        ErrorCode.CONFLICT,
        assertThrows(BusinessException.class, () -> request("replay", "11")).getCode());
    assertThrows(
        BusinessException.class,
        () ->
            ExecutionContexts.call(
                tenant,
                () ->
                    refunds.request(
                        new RefundRequestCommand(payment, usd("10"), "replay", "Changed reason"))));
    assertTrue(ExecutionContexts.call(tenant, () -> refunds.cancelRequest(first)));
    assertEquals(first, request("replay", "10"));
    assertEquals("CANCELLED", rows().getFirst().status());
    amounts("0", "0", "100");
  }

  @Test
  void cancellationIsMakerOnlyIdempotentAndCannotFollowMoneyReservation() {
    var first = request("cancel", "30");
    var otherMaker = tenant(bob, org, OrganizationRole.FINANCE, Environment.SANDBOX);
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(otherMaker, () -> refunds.cancelRequest(first)));
    assertTrue(ExecutionContexts.call(tenant, () -> refunds.cancelRequest(first)));
    assertFalse(ExecutionContexts.call(tenant, () -> refunds.cancelRequest(first)));
    var second = request("under-review", "10");
    var approved = approve(second);
    ExecutionContexts.call(executor, () -> contracts.reserve(approved));
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(tenant, () -> refunds.cancelRequest(second)));
    amounts("0", "10", "90");
  }

  @Test
  void ownerReclaimsUnreservedQuotaOnlyAfterMakerLosesAuthority() {
    var maker = tenant(bob, org, OrganizationRole.FINANCE, Environment.SANDBOX);
    var id = ExecutionContexts.call(maker, () -> refunds.request(command("orphan", "100")));
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(tenant, () -> refunds.cancelRequest(id)));
    ownerJdbc()
        .update(
            "UPDATE organization_memberships SET status='REMOVED' WHERE organization_id=? AND user_id=?",
            org,
            bob);
    assertTrue(ExecutionContexts.call(tenant, () -> refunds.cancelRequest(id)));
    assertFalse(ExecutionContexts.call(tenant, () -> refunds.cancelRequest(id)));
    amounts("0", "0", "100");
    assertEquals(
        alice,
        ownerJdbc()
            .queryForObject(
                "SELECT actor_id FROM audit_log WHERE subject_id=? AND action='ORPHANED_REFUND_CANCELLED'",
                UUID.class,
                id));
  }

  @Test
  void cancelledEvidenceCannotLaterBecomeAnApprovalOrMoneyReservation() {
    var id = request("cancelled-evidence", "100");
    var approval = prepare(id);
    var hash = tx.read(executor, () -> ledger.approval(approval).payloadHash());
    ExecutionContexts.call(tenant, () -> refunds.cancelRequest(id));
    assertThrows(DataAccessException.class, () -> prepare(id));
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(finance, () -> contracts.approve(approval, hash)));
    amounts("0", "0", "100");
  }

  @Test
  void quotaAndAttachedLedgerHoldAreCountedOnceAndUnknownRetainsBoth() {
    var id = request("unknown", "60");
    var approval = approve(id);
    ExecutionContexts.call(executor, () -> contracts.reserve(approval));
    amounts("0", "60", "40");
    var result = result(approval, "UNKNOWN", 101);
    ExecutionContexts.call(executor, () -> contracts.settle(result));
    ExecutionContexts.call(executor, () -> contracts.settle(result));
    assertEquals("UNKNOWN", rows().getFirst().status());
    amounts("0", "60", "40");
    assertThrows(DataAccessException.class, () -> request("cannot-reuse", "41"));
    assertEquals("UNKNOWN", tx.read(executor, () -> ledger.reservation(approval).state()));
  }

  @Test
  void internalAccountingTenTwentySeventyCompletesPartialThenFullWithoutClosingOriginalPayment() {
    for (var amount : List.of("10", "20", "70")) {
      var id = request("settle-" + amount, amount);
      var approval = approve(id);
      ExecutionContexts.call(executor, () -> contracts.reserve(approval));
      var evidence = result(approval, "SUCCEEDED", 102);
      ExecutionContexts.call(executor, () -> contracts.settle(evidence));
      ExecutionContexts.call(executor, () -> contracts.settle(evidence));
      if (amount.equals("10"))
        assertEquals(RefundCapacity.Summary.PARTIALLY_REFUNDED, capacity().summary());
    }
    amounts("100", "0", "0");
    assertEquals(RefundCapacity.Summary.FULLY_REFUNDED, capacity().summary());
    assertTrue(
        rows().stream()
            .allMatch(
                r -> r.status().equals("SUCCEEDED") && r.accountingStatus().equals("POSTED")));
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
  }

  @Test
  void failureReleasesQuotaAndFundsOnlyOnceAndChangedFinalEvidenceConflicts() {
    var id = request("failed", "100");
    var approval = approve(id);
    ExecutionContexts.call(executor, () -> contracts.reserve(approval));
    var evidence = result(approval, "FAILED", 103);
    ExecutionContexts.call(executor, () -> contracts.settle(evidence));
    ExecutionContexts.call(executor, () -> contracts.settle(evidence));
    amounts("0", "0", "100");
    assertEquals("FAILED", rows().getFirst().status());
    assertThrows(
        DataAccessException.class,
        () ->
            ExecutionContexts.call(
                executor, () -> contracts.settle(result(approval, "SUCCEEDED", 104))));
    assertNotEquals(id, request("next-request", "100"));
  }

  @Test
  void scopedTotalsAndRequestsDoNotExposeAnotherOrganizationOrEnvironment() {
    request("own", "10");
    for (var context :
        List.of(
            tenant(alice, otherOrg, OrganizationRole.OWNER, Environment.SANDBOX),
            tenant(alice, org, OrganizationRole.OWNER, Environment.LIVE))) {
      assertTrue(ExecutionContexts.call(context, () -> refunds.capacity(payment)).isEmpty());
      assertTrue(
          ExecutionContexts.call(context, () -> refunds.forPayment(payment, null, 50).items())
              .isEmpty());
      assertThrows(
          DataAccessException.class,
          () -> ExecutionContexts.call(context, () -> refunds.request(command("foreign", "10"))));
    }
  }

  @Test
  void requestCopiesOriginalReferencesAndRejectsRawDmlOrOwnerMutation() {
    var id = request("immutable", "10");
    var original =
        ownerJdbc()
            .queryForMap(
                "SELECT q.original_provider_reference,r.provider_account_id,r.merchant_provider_account_id FROM refund_requests q JOIN refunds r ON r.id=q.id WHERE q.id=?",
                id);
    assertEquals(root, original.get("provider_account_id"));
    assertEquals(binding, original.get("merchant_provider_account_id"));
    assertTrue(original.get("original_provider_reference").toString().contains("mock-card-sale"));
    assertThrows(
        DataAccessException.class,
        () ->
            ownerJdbc()
                .update(
                    "UPDATE refund_requests SET original_provider_reference='another' WHERE id=?",
                    id));
    assertThrows(
        DataAccessException.class,
        () -> ownerJdbc().update("UPDATE refunds SET amount=11 WHERE id=?", id));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                tenant,
                () -> {
                  runtime.update("DELETE FROM refund_requests WHERE id=?", id);
                  return null;
                }));
    var evidence = evidence(id);
    assertThrows(
        DataAccessException.class,
        () -> ownerJdbc().update("UPDATE outbox_events SET payload='{}' WHERE id=?", evidence));
  }

  @Test
  void rollbackRemovesRefundQuotaReceiptAuditAndBothEvents() {
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.write(
                tenant,
                () -> {
                  refunds.request(command("rollback", "100"));
                  throw new IllegalStateException("injected rollback");
                }));
    assertTrue(rows().isEmpty());
    amounts("0", "0", "100");
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM outbox_events WHERE organization_id=? AND event_type='REFUND_REQUESTED'",
                Long.class,
                org));
    request("rollback", "100");
    amounts("0", "100", "0");
  }

  @Test
  void missingCaptureWrongCurrencyOrUnavailableRefundCapabilityCannotAllocateQuota() {
    var unconfirmed = newPayment("unconfirmed");
    assertThrows(
        DataAccessException.class,
        () ->
            ExecutionContexts.call(
                tenant,
                () ->
                    refunds.request(
                        new RefundRequestCommand(
                            unconfirmed, usd("10"), "unconfirmed", "Reason"))));
    assertThrows(
        DataAccessException.class,
        () ->
            ExecutionContexts.call(
                tenant,
                () ->
                    refunds.request(
                        new RefundRequestCommand(
                            payment, Money.parse("10", "EUR"), "wrong-currency", "Reason"))));
    ownerJdbc().update("UPDATE provider_accounts SET refunds_enabled=false WHERE id=?", root);
    assertThrows(DataAccessException.class, () -> request("disabled", "10"));
    amounts("0", "0", "100");
  }

  @Test
  void independentFinanceAndPrivateLedgerHelpersRemainMandatory() {
    var id = request("independent", "10");
    var approval = prepare(id);
    ownerJdbc()
        .update(
            "INSERT INTO platform_user_roles(user_id,role) VALUES(?,'PLATFORM_FINANCE')", alice);
    var maker =
        new ExecutionContext(
            Scope.PLATFORM,
            Actor.USER,
            alice,
            alice + "@refund.example",
            0,
            null,
            entity,
            Environment.SANDBOX,
            Set.of("platform:ledger:approve"),
            0,
            "maker",
            null,
            null,
            null,
            null,
            Instant.now());
    var hash = tx.read(executor, () -> ledger.approval(approval).payloadHash());
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(maker, () -> contracts.approve(approval, hash)));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                executor,
                () ->
                    runtime.queryForObject("SELECT ledger_base_reserve(?)", UUID.class, approval)));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                tenant,
                () -> runtime.queryForObject("SELECT refund_amounts(?)", Object.class, payment)));
  }

  @Test
  void suspendedOrganizationCanFinishAnExistingReservedRefundButCannotRequestNewOnes() {
    var id = request("before-suspension", "100");
    var approval = approve(id);
    ExecutionContexts.call(executor, () -> contracts.reserve(approval));
    ownerJdbc().update("UPDATE organizations SET status='SUSPENDED' WHERE id=?", org);
    assertThrows(DataAccessException.class, () -> request("after-suspension", "1"));
    ExecutionContexts.call(executor, () -> contracts.settle(result(approval, "SUCCEEDED", 105)));
    assertEquals(
        "SUCCEEDED",
        ownerJdbc().queryForObject("SELECT status FROM refunds WHERE id=?", String.class, id));
    assertEquals(
        "100.0000",
        ownerJdbc()
            .queryForObject(
                "SELECT refunded::numeric(19,4)::text FROM refund_amounts(?)",
                String.class,
                payment));
  }
}
