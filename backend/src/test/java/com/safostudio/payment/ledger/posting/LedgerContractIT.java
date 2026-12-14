package com.safostudio.payment.ledger.posting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.fee.domain.RefundFeePolicy;
import com.safostudio.payment.ledger.account.service.TenantAccountQuery;
import com.safostudio.payment.ledger.posting.repository.LedgerContractRepository;
import com.safostudio.payment.ledger.posting.service.JournalPostingService;
import com.safostudio.payment.ledger.posting.service.LedgerContractService;
import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.rls.RlsDataSource;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Actor;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContext.Scope;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.user.domain.PlatformRole;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "spring.config.location=classpath:application-access-test.yaml")
@ActiveProfiles("access-test")
class LedgerContractIT {
  @Value("${spring.flyway.url}")
  String database;

  @Value("${spring.flyway.user}")
  String ownerUser;

  @Value("${spring.flyway.password}")
  String ownerPassword;

  @Value("${spring.datasource.password}")
  String runtimePassword;

  @Autowired LedgerContractService contracts;
  @Autowired LedgerContractRepository repository;
  @Autowired JournalPostingService postings;
  @Autowired TenantAccountQuery accounts;
  @Autowired ExecutionTransactions transactions;
  @Autowired JdbcTemplate runtime;
  private UUID entity,
      book,
      rootA,
      rootB,
      a,
      b,
      alice,
      bob,
      admin,
      bindingA,
      bindingB,
      bindingBOnA,
      paymentA,
      paymentB,
      service,
      grant;
  private UUID captureA, fundingA;
  private ExecutionContext executor, financeA, financeB, tenantA, tenantB;
  private long version = 1;

  @BeforeEach
  void fixture() {
    assertTrue(database.endsWith("/payment_test"));
    entity = UUID.randomUUID();
    book = UUID.randomUUID();
    rootA = UUID.randomUUID();
    rootB = UUID.randomUUID();
    a = UUID.randomUUID();
    b = UUID.randomUUID();
    alice = UUID.randomUUID();
    bob = UUID.randomUUID();
    admin = UUID.randomUUID();
    bindingA = UUID.randomUUID();
    bindingB = UUID.randomUUID();
    bindingBOnA = UUID.randomUUID();
    service = UUID.randomUUID();
    grant = UUID.randomUUID();
    var owner = owner();
    new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                owner.getDataSource()))
        .execute(
            status -> {
              owner.update(
                  "INSERT INTO platform_entities(id,name) VALUES(?,'Contract test')", entity);
              owner.update(
                  "INSERT INTO books(id,platform_entity_id,environment,currency) VALUES(?,?,'SANDBOX','USD')",
                  book,
                  entity);
              for (var user : List.of(alice, bob, admin))
                owner.update(
                    "INSERT INTO users(id,email,first_name,last_name,status,email_verified_at) VALUES(?,?,'Contract','Fixture','ACTIVE',now())",
                    user,
                    user + "@contract.example");
              owner.update(
                  "INSERT INTO platform_user_roles(user_id,role) VALUES(?,'PLATFORM_FINANCE'),(?,'PLATFORM_FINANCE'),(?,'PLATFORM_ADMIN')",
                  alice,
                  bob,
                  admin);
              owner.update(
                  "INSERT INTO organizations(id,name,created_by) VALUES(?,'Contract A',?),(?,'Contract B',?)",
                  a,
                  alice,
                  b,
                  bob);
              owner.update(
                  "INSERT INTO organization_memberships(id,organization_id,user_id,role) VALUES(?,?,?,'OWNER'),(?,?,?,'OWNER'),(?,?,?,'VIEWER')",
                  UUID.randomUUID(),
                  a,
                  alice,
                  UUID.randomUUID(),
                  b,
                  bob,
                  UUID.randomUUID(),
                  b,
                  alice);
              for (var root : List.of(rootA, rootB))
                owner.update(
                    "INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region,status,sales_enabled,refunds_enabled) VALUES(?,?,'SANDBOX','10000000-0000-0000-0000-000000000002',true,'TEST','ACTIVE',true,true)",
                    root,
                    entity);
              binding(owner, bindingA, a, rootA);
              binding(owner, bindingB, b, rootB);
              binding(owner, bindingBOnA, b, rootA);
              owner.update(
                  "INSERT INTO service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at) VALUES(?,'PLATFORM',?,?,'SANDBOX',?,ARRAY['platform:ledger:post','platform:ledger:repair','platform:treasury:execute'],now()+interval '1 hour')",
                  grant,
                  entity,
                  entity,
                  service);
              for (var org : List.of(a, b)) {
                var policy = UUID.randomUUID();
                owner.update(
                    "INSERT INTO pricing_policies(id,platform_entity_id,environment,code) VALUES(?,?,'SANDBOX',?)",
                    policy,
                    entity,
                    policy.toString());
                owner.update(
                    "INSERT INTO fee_agreements(id,organization_id,environment,platform_entity_id,pricing_policy_id,currency,fixed_amount,percentage) VALUES(?,?,'SANDBOX',?,?,'USD',1,0)",
                    UUID.randomUUID(),
                    org,
                    entity,
                    policy);
              }
              return null;
            });
    executor = serviceContext(Environment.SANDBOX, grant);
    financeA = finance(alice, Environment.SANDBOX, Instant.now());
    financeB = finance(bob, Environment.SANDBOX, Instant.now());
    tenantA = tenant(alice, a);
    tenantB = tenant(bob, b);
    paymentA = payment(a, bindingA, rootA);
    paymentB = payment(b, bindingB, rootB);
    for (var source : List.of(rootA, rootB))
      owner()
          .update(
              "INSERT INTO treasury_policies(provider_account_id,currency,minimum_liquidity,maximum_payout,enabled) VALUES(?,'USD',0,1000,true)",
              source);
    captureA =
        call(
            () ->
                postings.capture(
                    receipt(a, paymentA, "PAYMENT_CAPTURE_CONFIRMED", "PAYMENT", "{}")));
    fundingA =
        call(
            () ->
                postings.funding(
                    receipt(a, paymentA, "PAYMENT_FUNDING_CONFIRMED", "PAYMENT", "{}"), usd("3")));
    call(
        () -> postings.capture(receipt(b, paymentB, "PAYMENT_CAPTURE_CONFIRMED", "PAYMENT", "{}")));
    call(
        () ->
            postings.funding(
                receipt(b, paymentB, "PAYMENT_FUNDING_CONFIRMED", "PAYMENT", "{}"), usd("3")));
  }

  @AfterEach
  void contextIsCleared() {
    assertNull(ExecutionContexts.current());
  }

  @Test
  void reserveUnknownSuccessPreservesBothBooksAndDeduplicatesFinalOutcomes() {
    var request = request(a, bindingA, "PAYOUT", "20", alice);
    var approval = approved(request, financeB);
    assertEquals(approval, call(() -> contracts.reserve(approval)));
    assertEquals(approval, call(() -> contracts.reserve(approval)));
    amount("76", balance(tenantA, "MERCHANT_AVAILABLE"));
    amount("20", balance(tenantA, "MERCHANT_PAYOUT_RESERVED"));
    call(() -> contracts.settle(result(a, approval, "UNKNOWN")));
    assertEquals("UNKNOWN", reservation(approval).state());
    amount("20", balance(tenantA, "MERCHANT_PAYOUT_RESERVED"));
    var success = result(a, approval, "SUCCEEDED");
    call(() -> contracts.settle(success));
    call(() -> contracts.settle(success));
    call(() -> contracts.settle(result(a, approval, "UNKNOWN")));
    assertEquals("CONSUMED", reservation(approval).state());
    amount("0", balance(tenantA, "MERCHANT_PAYOUT_RESERVED"));
    amount("77", source(rootA));
    amount("96", balance(tenantB, "MERCHANT_AVAILABLE"));
    state("23505", () -> call(() -> contracts.settle(result(a, approval, "FAILED"))));
    assertEquals(6L, journalCount());
  }

  @Test
  void unknownFailureReleasesBothMerchantAndSharedSourceExactlyOnce() {
    var first = approved(request(a, bindingA, "PAYOUT", "96", alice), financeB);
    var second = approved(request(b, bindingBOnA, "PAYOUT", "96", bob), financeA);
    call(() -> contracts.reserve(first));
    call(() -> contracts.settle(result(a, first, "UNKNOWN")));
    state("23514", () -> call(() -> contracts.reserve(second)));
    var failure = result(a, first, "FAILED");
    call(() -> contracts.settle(failure));
    call(() -> contracts.settle(failure));
    amount("96", balance(tenantA, "MERCHANT_AVAILABLE"));
    amount("97", source(rootA));
    call(() -> contracts.reserve(second));
    assertEquals("OPEN", reservation(second).state());
    amount("0", balance(tenantB, "MERCHANT_AVAILABLE"));
  }

  @Test
  void concurrentTenantsCannotReserveTheSamePspCashTwice() throws Exception {
    var first = approved(request(a, bindingA, "PAYOUT", "60", alice), financeB);
    var second = approved(request(b, bindingBOnA, "PAYOUT", "60", bob), financeA);
    var start = new CountDownLatch(1);
    var source =
        new RlsDataSource(new DriverManagerDataSource(database, "app_user", runtimePassword));
    try (var pool = Executors.newFixedThreadPool(2)) {
      var futures =
          List.of(first, second).stream()
              .map(
                  id ->
                      pool.submit(
                          () -> {
                            start.await();
                            return ExecutionContexts.callChecked(
                                executor,
                                () -> {
                                  try (var c = source.getConnection()) {
                                    c.setAutoCommit(false);
                                    try (var ps = c.prepareStatement("SELECT ledger_reserve(?)")) {
                                      ps.setObject(1, id);
                                      try (var r = ps.executeQuery()) {
                                        assertTrue(r.next());
                                        c.commit();
                                        return true;
                                      }
                                    } catch (SQLException error) {
                                      c.rollback();
                                      assertEquals("23514", error.getSQLState());
                                      return false;
                                    }
                                  }
                                });
                          }))
              .toList();
      start.countDown();
      int succeeded = 0;
      for (var future : futures) if (future.get(20, TimeUnit.SECONDS)) succeeded++;
      assertEquals(1, succeeded);
    }
    amount(
        "60",
        owner()
            .queryForObject(
                "SELECT sum(amount)::text FROM ledger_reservations WHERE book_id=? AND state='OPEN'",
                String.class,
                book));
    assertEquals(5L, journalCount());
  }

  @Test
  void approvalsRejectSelfAdminWrongHashAndUnapprovedExecution() {
    var evidence = request(a, bindingA, "PAYOUT", "20", alice);
    var id = call(() -> contracts.prepare(evidence));
    var proposal = approval(id);
    state(
        "42501",
        () ->
            ExecutionContexts.call(financeA, () -> contracts.approve(id, proposal.payloadHash())));
    state(
        "42501",
        () -> ExecutionContexts.call(financeB, () -> contracts.approve(id, "0".repeat(64))));
    assertThrows(
        AccessDeniedException.class,
        () -> ExecutionContexts.call(tenantA, () -> contracts.approve(id, proposal.payloadHash())));
    var operator =
        new ExecutionContext(
            Scope.PLATFORM,
            Actor.USER,
            admin,
            admin + "@contract.example",
            0,
            null,
            entity,
            Environment.SANDBOX,
            PlatformRole.PLATFORM_ADMIN.permissions(),
            0,
            "admin",
            null,
            null,
            null,
            null,
            Instant.now());
    assertThrows(
        AccessDeniedException.class,
        () ->
            ExecutionContexts.call(operator, () -> contracts.approve(id, proposal.payloadHash())));
    state(
        "42501",
        () ->
            transactions.write(
                operator,
                () ->
                    runtime.queryForObject(
                        "SELECT ledger_approve(?,?)", UUID.class, id, proposal.payloadHash())));
    state("42501", () -> call(() -> contracts.reserve(id)));
    assertEquals(4L, journalCount());
  }

  @Test
  void changedRequestAndRevokedSourceOrApproverNeverUseOldApproval() {
    var evidence = request(a, bindingA, "PAYOUT", "20", alice);
    var id = approved(evidence, financeB);
    owner()
        .update(
            "UPDATE outbox_events SET payload=jsonb_set(payload,'{amount}','\"21\"') WHERE id=?",
            evidence);
    state("42501", () -> call(() -> contracts.reserve(id)));
    var another = approved(request(a, bindingA, "PAYOUT", "20", alice), financeB);
    owner().update("UPDATE users SET auth_version=auth_version+1 WHERE id=?", bob);
    state("42501", () -> call(() -> contracts.reserve(another)));
    assertEquals(4L, journalCount());
  }

  @Test
  void selectedViewerMembershipCannotBorrowOwnerOrPlatformFinanceAuthority() {
    state(
        "42501",
        () -> call(() -> contracts.prepare(request(b, bindingBOnA, "PAYOUT", "20", alice))));
    var id = approved(request(a, bindingA, "PAYOUT", "20", alice), financeB);
    owner()
        .update(
            "UPDATE organization_memberships SET version=version+1 WHERE organization_id=? AND user_id=?",
            a,
            alice);
    state("42501", () -> call(() -> contracts.reserve(id)));
    assertEquals(4L, journalCount());
  }

  @Test
  void expiredApprovalAndImmutablePayloadCannotBeReused() throws Exception {
    var evidence = request(a, bindingA, "PAYOUT", "20", alice);
    var id =
        transactions.write(
            executor,
            () ->
                runtime.queryForObject(
                    "SELECT ledger_prepare_approval(?,1)", UUID.class, evidence));
    var proposal = approval(id);
    ExecutionContexts.call(financeB, () -> contracts.approve(id, proposal.payloadHash()));
    state("23514", () -> owner().update("UPDATE ledger_approvals SET payload='{}' WHERE id=?", id));
    Thread.sleep(1100);
    state("42501", () -> call(() -> contracts.reserve(id)));
    assertEquals(4L, journalCount());
  }

  @Test
  void refundCapacityAndExplicitFeePolicyDoNotSpendAnotherMerchantsFunds() {
    var extra = payment(a, bindingA, rootA);
    call(() -> postings.capture(receipt(a, extra, "PAYMENT_CAPTURE_CONFIRMED", "PAYMENT", "{}")));
    call(
        () ->
            postings.funding(
                receipt(a, extra, "PAYMENT_FUNDING_CONFIRMED", "PAYMENT", "{}"), usd("3")));
    var first = approved(request(a, paymentA, "REFUND", "60", alice), financeB);
    call(() -> contracts.reserve(first));
    var tooMuch = approved(request(a, paymentA, "REFUND", "50", alice), financeB);
    state("23514", () -> call(() -> contracts.reserve(tooMuch)));
    call(() -> contracts.settle(result(a, first, "FAILED")));
    call(() -> contracts.reserve(tooMuch));
    call(() -> contracts.settle(result(a, tooMuch, "SUCCEEDED")));
    var excess = approved(request(a, paymentA, "REFUND", "51", alice), financeB);
    state("23514", () -> call(() -> contracts.reserve(excess)));
    amount("142", balance(tenantA, "MERCHANT_AVAILABLE"));
    amount("96", balance(tenantB, "MERCHANT_AVAILABLE"));
    assertTrue(approval(tooMuch).payload().contains(RefundFeePolicy.ORIGINAL));
    assertTrue(approval(tooMuch).payload().contains(RefundFeePolicy.ADDITIONAL));
    amount("0", RefundFeePolicy.additionalFee(usd("50")).decimal());
    amount("0", RefundFeePolicy.returnedOriginal(usd("1")).decimal());
    amount(
        "3",
        owner()
            .queryForObject(
                "SELECT sum(CASE e.side WHEN 'CREDIT' THEN e.amount ELSE -e.amount END)::text FROM ledger_accounts a JOIN ledger_entries e ON e.account_id=a.id WHERE a.book_id=? AND a.account_kind='FEE_INCOME'",
                String.class,
                book));
  }

  @Test
  void postPayoutRefundShortfallFailsClosedInsteadOfUsingTenantBCash() {
    var payout = approved(request(a, bindingA, "PAYOUT", "96", alice), financeB);
    call(() -> contracts.reserve(payout));
    call(() -> contracts.settle(result(a, payout, "SUCCEEDED")));
    var refund = approved(request(a, paymentA, "REFUND", "10", alice), financeB);
    state("23514", () -> call(() -> contracts.reserve(refund)));
    amount("0", balance(tenantA, "MERCHANT_AVAILABLE"));
    amount("96", balance(tenantB, "MERCHANT_AVAILABLE"));
    amount("97", source(rootB));
  }

  @Test
  void approvedReversalUsesImmutableCounterEntriesAndCannotRunOutOfOrder() {
    var captureApproval = approved(repair(captureA), financeB);
    state("23514", () -> call(() -> contracts.reverse(captureApproval)));
    var fundingApproval = approved(repair(fundingA), financeB);
    var reverse = call(() -> contracts.reverse(fundingApproval));
    assertEquals(reverse, call(() -> contracts.reverse(fundingApproval)));
    amount("100", balance(tenantA, "MERCHANT_PENDING"));
    amount("0", balance(tenantA, "MERCHANT_AVAILABLE"));
    call(() -> contracts.reverse(captureApproval));
    amount("0", balance(tenantA, "MERCHANT_PENDING"));
    amount("0", source(rootA));
    amount("96", balance(tenantB, "MERCHANT_AVAILABLE"));
    var again = approved(repair(fundingA), financeB);
    state("23505", () -> call(() -> contracts.reverse(again)));
    assertEquals(
        2L,
        owner()
            .queryForObject(
                "SELECT count(*) FROM ledger_journals WHERE platform_entity_id=? AND reverses_journal_id IS NOT NULL",
                Long.class,
                entity));
    state(
        "23514",
        () ->
            owner()
                .update("UPDATE ledger_entries SET amount=amount+1 WHERE journal_id=?", fundingA));
  }

  @Test
  void reversedCaptureCannotFundEvenWhenAnotherPaymentHasPendingFunds() {
    var second = payment(a, bindingA, rootA);
    var capture =
        call(
            () ->
                postings.capture(receipt(a, second, "PAYMENT_CAPTURE_CONFIRMED", "PAYMENT", "{}")));
    var approval = approved(repair(capture), financeB);
    call(() -> contracts.reverse(approval));
    var pending = payment(a, bindingA, rootA);
    call(() -> postings.capture(receipt(a, pending, "PAYMENT_CAPTURE_CONFIRMED", "PAYMENT", "{}")));
    var event = receipt(a, second, "PAYMENT_FUNDING_CONFIRMED", "PAYMENT", "{}");
    state("23514", () -> call(() -> postings.funding(event, usd("3"))));
    amount("100", balance(tenantA, "MERCHANT_PENDING"));
  }

  @Test
  void pendingBalanceOfAnotherPaymentCannotAuthorizeOutOfOrderReversal() {
    var pending = payment(a, bindingA, rootA);
    call(() -> postings.capture(receipt(a, pending, "PAYMENT_CAPTURE_CONFIRMED", "PAYMENT", "{}")));
    var approval = approved(repair(captureA), financeB);
    state("23514", () -> call(() -> contracts.reverse(approval)));
    amount("100", balance(tenantA, "MERCHANT_PENDING"));
  }

  @Test
  void captureWithRefundReservationOrCompletedRefundCannotBeReversed() {
    var second = payment(a, bindingA, rootA);
    var capture =
        call(
            () ->
                postings.capture(receipt(a, second, "PAYMENT_CAPTURE_CONFIRMED", "PAYMENT", "{}")));
    var refund = approved(request(a, second, "REFUND", "30", alice), financeB);
    call(() -> contracts.reserve(refund));
    var reversal = approved(repair(capture), financeB);
    state("23514", () -> call(() -> contracts.reverse(reversal)));
    call(() -> contracts.settle(result(a, refund, "SUCCEEDED")));
    state("23514", () -> call(() -> contracts.reverse(reversal)));
    amount("100", balance(tenantA, "MERCHANT_PENDING"));
  }

  @Test
  void repairCannotConsumeUnknownOrOpenFundingReservations() {
    var id = approved(request(a, bindingA, "PAYOUT", "60", alice), financeB);
    call(() -> contracts.reserve(id));
    call(() -> contracts.settle(result(a, id, "UNKNOWN")));
    var repair = approved(repair(fundingA), financeB);
    state("23514", () -> call(() -> contracts.reverse(repair)));
    assertEquals("UNKNOWN", reservation(id).state());
    call(() -> contracts.settle(result(a, id, "FAILED")));
    assertNotNull(call(() -> contracts.reverse(repair)));
  }

  @Test
  void wrongEvidenceAndRollbackDoNotReleaseOrCreateFinancialEffects() {
    var id = approved(request(a, bindingA, "PAYOUT", "20", alice), financeB);
    assertThrows(
        IllegalStateException.class,
        () ->
            transactions.write(
                executor,
                () -> {
                  contracts.reserve(id);
                  throw new IllegalStateException("rollback");
                }));
    assertEquals(4L, journalCount());
    amount("96", balance(tenantA, "MERCHANT_AVAILABLE"));
    call(() -> contracts.reserve(id));
    state("42501", () -> call(() -> contracts.settle(result(b, id, "SUCCEEDED"))));
    state("23514", () -> owner().update("UPDATE ledger_reservations SET amount=21 WHERE id=?", id));
    state(
        "42501",
        () ->
            transactions.write(
                executor,
                () ->
                    runtime.update(
                        "UPDATE ledger_reservations SET state='RELEASED' WHERE id=?", id)));
    assertEquals("OPEN", reservation(id).state());
  }

  private UUID approved(UUID evidence, ExecutionContext approver) {
    var id = call(() -> contracts.prepare(evidence));
    var proposal = approval(id);
    ExecutionContexts.call(approver, () -> contracts.approve(id, proposal.payloadHash()));
    return id;
  }

  @Test
  void approvalAuditRetainsActualActorsAndRollsBackWithTheApproval() {
    var id = approved(request(a, bindingA, "PAYOUT", "20", alice), financeB);
    var actions =
        owner()
            .queryForList(
                "SELECT action,actor_kind,actor_id,scope_kind,approval_id FROM audit_log WHERE subject_id=? ORDER BY created_at,id",
                id);
    assertEquals(3, actions.size());
    assertTrue(
        actions.stream()
            .anyMatch(
                row ->
                    row.get("action").equals("LEDGER_APPROVAL_PREPARED")
                        && row.get("actor_id").equals(service)));
    assertTrue(
        actions.stream()
            .anyMatch(
                row ->
                    row.get("action").equals("LEDGER_APPROVED")
                        && row.get("actor_id").equals(bob)));
    assertTrue(
        actions.stream()
            .anyMatch(
                row ->
                    row.get("action").equals("LEDGER_APPROVAL_GRANTED")
                        && row.get("scope_kind").equals("PLATFORM")
                        && row.get("approval_id").equals(id)
                        && row.get("actor_id").equals(bob)));
    var pending = call(() -> contracts.prepare(request(a, bindingA, "PAYOUT", "10", alice)));
    var hash = approval(pending).payloadHash();
    assertThrows(
        IllegalStateException.class,
        () ->
            transactions.write(
                financeB,
                () -> {
                  contracts.approve(pending, hash);
                  throw new IllegalStateException("Rollback approval");
                }));
    assertEquals("PENDING", approval(pending).state());
    assertEquals(
        0L,
        owner()
            .queryForObject(
                "SELECT count(*) FROM audit_log WHERE subject_id=? AND action IN ('LEDGER_APPROVED','LEDGER_APPROVAL_GRANTED')",
                Long.class,
                pending));
  }

  @Test
  void liveApprovalRequiresRecentAuthenticationAndNeverUsesSandboxAuthority() {
    var provider = UUID.randomUUID();
    var root = UUID.randomUUID();
    var liveBook = UUID.randomUUID();
    var binding = UUID.randomUUID();
    var liveGrant = UUID.randomUUID();
    owner()
        .update(
            "INSERT INTO providers(id,code,adapter_key,sandbox_only) VALUES(?,?,'external-test',false)",
            provider,
            "LC-" + provider);
    owner()
        .update(
            "INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region) VALUES(?,?,'LIVE',?,false,'TEST')",
            root,
            entity,
            provider);
    owner()
        .update(
            "INSERT INTO books(id,platform_entity_id,environment,currency) VALUES(?,?,'LIVE','USD')",
            liveBook,
            entity);
    owner()
        .update(
            "INSERT INTO merchant_provider_accounts(id,organization_id,environment,platform_entity_id,provider_account_id) VALUES(?,?,'LIVE',?,?)",
            binding,
            a,
            entity,
            root);
    owner()
        .update(
            "INSERT INTO service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at) VALUES(?,'PLATFORM',?,?,'LIVE',?,ARRAY['platform:ledger:post'],now()+interval '1 hour')",
            liveGrant,
            entity,
            entity,
            service);
    var livePayment = UUID.randomUUID();
    owner()
        .update(
            "INSERT INTO payments(id,organization_id,environment,merchant_provider_account_id,platform_entity_id,provider_account_id,amount,currency) VALUES(?,?,'LIVE',?,?,?,100,'USD')",
            livePayment,
            a,
            binding,
            entity,
            root);
    var evidence =
        event(
            "ORGANIZATION",
            a,
            "LIVE",
            a,
            livePayment,
            "LEDGER_RESERVATION_REQUESTED",
            "PAYMENT",
            "USER",
            alice,
            "{\"kind\":\"REFUND\",\"amount\":\"1\",\"currency\":\"USD\",\"requestReference\":\""
                + UUID.randomUUID()
                + "\",\"reason\":\"Live approval metadata only\",\"authenticationVersion\":0,\"membershipVersion\":0}");
    var live = serviceContext(Environment.LIVE, liveGrant);
    var id = ExecutionContexts.call(live, () -> contracts.prepare(evidence));
    var proposal = transactions.read(live, () -> repository.approval(id));
    state(
        "42501",
        () ->
            ExecutionContexts.call(financeB, () -> contracts.approve(id, proposal.payloadHash())));
    var old = finance(bob, Environment.LIVE, Instant.now().minusSeconds(3600));
    state(
        "42501",
        () -> ExecutionContexts.call(old, () -> contracts.approve(id, proposal.payloadHash())));
    var recent = finance(bob, Environment.LIVE, Instant.now());
    assertEquals(
        id, ExecutionContexts.call(recent, () -> contracts.approve(id, proposal.payloadHash())));
    assertEquals(4L, journalCount());
  }

  @Test
  void userEventsCannotPretendToBeConfirmationsAndFinancialEvidenceCannotBeEdited() {
    state(
        "23514",
        () ->
            event(
                "ORGANIZATION",
                a,
                "SANDBOX",
                a,
                paymentA,
                "PAYMENT_CAPTURE_CONFIRMED",
                "PAYMENT",
                "USER",
                alice,
                "{}"));
    var evidence =
        owner()
            .queryForObject(
                "SELECT evidence_event_id FROM ledger_journals WHERE id=?", UUID.class, captureA);
    state(
        "23514",
        () -> owner().update("UPDATE outbox_events SET payload='{}' WHERE id=?", evidence));
    state("23514", () -> owner().update("DELETE FROM outbox_events WHERE id=?", evidence));
  }

  private LedgerContractRepository.Approval approval(UUID id) {
    return transactions.read(executor, () -> repository.approval(id));
  }

  private LedgerContractRepository.Reservation reservation(UUID id) {
    return transactions.read(executor, () -> repository.reservation(id));
  }

  private <T> T call(Supplier<T> action) {
    return ExecutionContexts.call(executor, action);
  }

  private UUID request(UUID org, UUID aggregate, String kind, String amount, UUID actor) {
    var reference = UUID.randomUUID().toString();
    var evidence =
        event(
            "ORGANIZATION",
            org,
            "SANDBOX",
            org,
            aggregate,
            "LEDGER_RESERVATION_REQUESTED",
            kind.equals("REFUND") ? "PAYMENT" : "MERCHANT_PROVIDER_ACCOUNT",
            "USER",
            actor,
            "{\"kind\":\""
                + kind
                + "\",\"amount\":\""
                + amount
                + "\",\"currency\":\"USD\",\"requestReference\":\""
                + reference
                + "\",\"reason\":\"Recorded test request\",\"authenticationVersion\":0,\"membershipVersion\":0}");
    if (kind.equals("PAYOUT")) {
      var destination = UUID.randomUUID();
      var payout = UUID.randomUUID();
      var root =
          owner()
              .queryForObject(
                  "SELECT provider_account_id FROM merchant_provider_accounts WHERE id=?",
                  UUID.class,
                  aggregate);
      long revision =
          owner()
              .queryForObject(
                  "SELECT COALESCE(max(version),0)+1 FROM payout_destinations WHERE binding_id=?",
                  Long.class,
                  aggregate);
      var verifier = actor.equals(alice) ? bob : alice;
      owner()
          .update(
              "INSERT INTO payout_destinations(id,organization_id,environment,binding_id,version,beneficiary_reference,currency,requested_by,state,verified_by,verified_auth_version,verification_reference) VALUES(?,?,'SANDBOX',?,?,'mock-bank:ledger-fixture','USD',?,'VERIFIED',?,0,'bank-fixture-confirmation')",
              destination,
              org,
              aggregate,
              revision,
              actor,
              verifier);
      owner()
          .update(
              "INSERT INTO payout_requests(id,organization_id,environment,platform_entity_id,binding_id,provider_account_id,destination_id,destination_version,beneficiary_reference,amount,currency,request_reference,reason,requested_by,evidence_id) VALUES(?,?,'SANDBOX',?,?,?,?,?,'mock-bank:ledger-fixture',?::numeric,'USD',?,'Recorded test request',?,?)",
              payout,
              org,
              entity,
              aggregate,
              root,
              destination,
              revision,
              amount,
              reference,
              actor,
              evidence);
    }
    return evidence;
  }

  private UUID repair(UUID journal) {
    return event(
        "PLATFORM",
        entity,
        "SANDBOX",
        null,
        journal,
        "LEDGER_REPAIR_REQUESTED",
        "JOURNAL",
        "USER",
        alice,
        "{\"requestReference\":\""
            + UUID.randomUUID()
            + "\",\"reason\":\"Correct approved accounting evidence\",\"authenticationVersion\":0}");
  }

  private UUID receipt(
      UUID org, UUID aggregate, String type, String aggregateType, String payload) {
    return event(
        "ORGANIZATION",
        org,
        "SANDBOX",
        org,
        aggregate,
        type,
        aggregateType,
        "SERVICE",
        service,
        payload);
  }

  private UUID result(UUID org, UUID reservation, String outcome) {
    return receipt(org, reservation, "RESERVATION_" + outcome, "LEDGER_RESERVATION", "{}");
  }

  private UUID event(
      String scope,
      UUID scopeId,
      String env,
      UUID org,
      UUID aggregate,
      String type,
      String aggregateType,
      String actorKind,
      UUID actor,
      String payload) {
    var id = UUID.randomUUID();
    owner()
        .update(
            "INSERT INTO outbox_events(id,scope_kind,scope_id,organization_id,platform_entity_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload) VALUES(?,?,?,?,?,?,?,1,?,?,?,?,?,'contract-test',?::jsonb)",
            id,
            scope,
            scopeId,
            org,
            scope.equals("PLATFORM") ? entity : null,
            env,
            type,
            aggregateType,
            aggregate,
            version++,
            actorKind,
            actor,
            payload);
    return id;
  }

  private UUID payment(UUID org, UUID binding, UUID root) {
    var id = UUID.randomUUID();
    owner()
        .update(
            "INSERT INTO payments(id,organization_id,environment,merchant_provider_account_id,platform_entity_id,provider_account_id,amount,currency) VALUES(?,?,'SANDBOX',?,?,?,100,'USD')",
            id,
            org,
            binding,
            entity,
            root);
    return id;
  }

  private void binding(JdbcTemplate jdbc, UUID id, UUID org, UUID root) {
    jdbc.update(
        "INSERT INTO merchant_provider_accounts(id,organization_id,environment,platform_entity_id,provider_account_id,verification_status,sales_enabled,refunds_enabled) VALUES(?,?,'SANDBOX',?,?,'VERIFIED',true,true)",
        id,
        org,
        entity,
        root);
  }

  private ExecutionContext serviceContext(Environment env, UUID grantId) {
    return new ExecutionContext(
        Scope.PLATFORM,
        Actor.SERVICE,
        service,
        null,
        0,
        null,
        entity,
        env,
        Set.of("platform:ledger:post", "platform:ledger:repair", "platform:treasury:execute"),
        0,
        "contracts",
        null,
        grantId,
        null,
        null,
        null);
  }

  private ExecutionContext finance(UUID user, Environment env, Instant authenticated) {
    return new ExecutionContext(
        Scope.PLATFORM,
        Actor.USER,
        user,
        user + "@contract.example",
        0,
        null,
        entity,
        env,
        PlatformRole.PLATFORM_FINANCE.permissions(),
        0,
        "finance",
        null,
        null,
        null,
        null,
        authenticated);
  }

  private ExecutionContext tenant(UUID user, UUID org) {
    return new ExecutionContext(
        Scope.ORGANIZATION,
        Actor.USER,
        user,
        user + "@contract.example",
        0,
        org,
        null,
        Environment.SANDBOX,
        OrganizationRole.OWNER.permissions(Environment.SANDBOX),
        0,
        "tenant",
        null,
        null,
        null,
        null,
        Instant.now());
  }

  private String balance(ExecutionContext tenant, String kind) {
    return ExecutionContexts.call(tenant, accounts::balances).stream()
        .filter(r -> r.kind().equals(kind))
        .findFirst()
        .orElseThrow()
        .amount();
  }

  private String source(UUID root) {
    return owner()
        .queryForObject(
            "SELECT COALESCE(sum(e.amount*CASE e.side WHEN 'DEBIT' THEN 1 ELSE -1 END),0)::text FROM ledger_entries e JOIN ledger_accounts a ON a.id=e.account_id WHERE a.book_id=? AND a.provider_account_id=? AND a.account_kind='PSP_AVAILABLE'",
            String.class,
            book,
            root);
  }

  private long journalCount() {
    return owner()
        .queryForObject(
            "SELECT count(*) FROM ledger_journals WHERE platform_entity_id=?", Long.class, entity);
  }

  private static Money usd(String value) {
    return Money.parse(value, "USD");
  }

  private static void amount(String expected, String actual) {
    assertEquals(0, new BigDecimal(expected).compareTo(new BigDecimal(actual)));
  }

  private JdbcTemplate owner() {
    return new JdbcTemplate(new DriverManagerDataSource(database, ownerUser, ownerPassword));
  }

  private static void state(String state, org.junit.jupiter.api.function.Executable action) {
    var error = assertThrows(DataAccessException.class, action);
    assertTrue(error.getMostSpecificCause() instanceof SQLException, error.toString());
    assertEquals(state, ((SQLException) error.getMostSpecificCause()).getSQLState());
  }
}
