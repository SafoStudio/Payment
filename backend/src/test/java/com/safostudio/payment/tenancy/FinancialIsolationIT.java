package com.safostudio.payment.tenancy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.fee.repository.FeeRepository;
import com.safostudio.payment.ledger.account.repository.AccountRepository;
import com.safostudio.payment.ledger.audit.repository.AuditLogRepository;
import com.safostudio.payment.ledger.audit.service.AuditLogService;
import com.safostudio.payment.ledger.idempotency.repository.IdempotencyRepository;
import com.safostudio.payment.ledger.outbox.repository.OutboxEventRepository;
import com.safostudio.payment.notification.repository.NotificationRepository;
import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.payment.domain.Payment;
import com.safostudio.payment.payment.repository.PaymentRepository;
import com.safostudio.payment.provider.repository.ProviderAccountRepository;
import com.safostudio.payment.refund.repository.RefundRepository;
import com.safostudio.payment.routing.repository.RoutingRuleRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.DataScope;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Actor;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContext.Scope;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.user.auth.service.IdentityTokenService;
import com.safostudio.payment.user.auth.service.IdentityTokenService.Purpose;
import com.safostudio.payment.worker.domain.WorkerLease;
import com.safostudio.payment.worker.repository.WorkerClaims;
import com.safostudio.payment.worker.repository.WorkerTaskRepository;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Runtime-role SQL against only the payment_test database; never the dev database. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "spring.config.location=classpath:application-access-test.yaml")
@ActiveProfiles("access-test")
class FinancialIsolationIT {
  @Value("${spring.flyway.url}")
  private String DB;

  @Value("${spring.flyway.user}")
  private String ownerUser;

  @Value("${spring.flyway.password}")
  private String ownerPassword;

  private static final UUID ENTITY = UUID.fromString("10000000-0000-0000-0000-000000000001");
  private static final UUID ROOT = UUID.fromString("10000000-0000-0000-0000-000000000003");
  private static final UUID BOOK = UUID.fromString("10000000-0000-0000-0000-000000000004");

  @Value("${spring.datasource.password}")
  private String workerPassword;

  @Autowired ExecutionTransactions tx;
  @Autowired PlatformTransactionManager manager;
  @Autowired JdbcTemplate jdbc;
  @Autowired PaymentRepository payments;
  @Autowired RefundRepository refunds;
  @Autowired RoutingRuleRepository routing;
  @Autowired IdempotencyRepository keys;
  @Autowired OutboxEventRepository outbox;
  @Autowired WorkerTaskRepository tasks;
  @Autowired ProviderAccountRepository providers;
  @Autowired AccountRepository accounts;
  @Autowired AuditLogRepository audit;
  @Autowired AuditLogService auditWriter;
  @Autowired FeeRepository fees;
  @Autowired NotificationRepository notifications;
  @Autowired IdentityTokenService identityTokens;
  @Autowired com.safostudio.payment.ledger.account.service.TenantAccountQuery accountQueries;
  @Autowired com.safostudio.payment.fee.service.TenantFeeQuery feeQueries;
  @Autowired com.safostudio.payment.ledger.audit.service.TenantAuditQuery auditQueries;

  @Autowired
  com.safostudio.payment.notification.service.TenantNotificationQuery notificationQueries;

  private UUID alice, bob, a, b, bindingA, bindingB, paymentA, paymentB, service, grant;

  @Test
  void workspaceMetadataUsesTheSameAuthorityAndNeverReturnsPooledAssets() {
    var metadata = ExecutionContexts.call(ca, accountQueries::accounts);
    assertEquals(1, metadata.size());
    assertEquals("MERCHANT_AVAILABLE", metadata.getFirst().kind());
    assertTrue(ExecutionContexts.call(ca, () -> feeQueries.agreements("USD")).isEmpty());
    assertThrows(AccessDeniedException.class, accountQueries::accounts);
    assertThrows(
        AccessDeniedException.class,
        () ->
            ExecutionContexts.call(
                platform(alice, "platform:treasury:read"), accountQueries::accounts));
    assertThrows(
        AccessDeniedException.class,
        () ->
            ExecutionContexts.call(
                context(alice, b, Environment.SANDBOX, OrganizationRole.VIEWER),
                accountQueries::accounts));
  }

  @Test
  void workspaceAuditPaginationBindsCursorToOrganizationEnvironmentAndResource() {
    tx.write(
        ca,
        () -> {
          for (int i = 0; i < 51; i++) auditWriter.recordAction(paymentA, "WORKSPACE_PAGE_TEST");
          return null;
        });
    var first = ExecutionContexts.call(ca, () -> auditQueries.page(null));
    assertEquals(50, first.items().size());
    assertTrue(first.hasMore());
    var next = ExecutionContexts.call(ca, () -> auditQueries.page(first.nextCursor()));
    assertEquals(1, next.items().size());
    assertFalse(next.hasMore());
    assertTrue(
        next.items().stream()
            .noneMatch(
                row ->
                    first.items().stream().anyMatch(previous -> previous.id().equals(row.id()))));
    assertThrows(
        BusinessException.class,
        () -> ExecutionContexts.call(cb, () -> auditQueries.page(first.nextCursor())));
    assertThrows(
        BusinessException.class,
        () -> ExecutionContexts.call(ca, () -> notificationQueries.page(first.nextCursor())));
  }

  @Test
  void workspaceInboxOnlyReadsAndMarksCurrentRecipientsNotifications() throws Exception {
    UUID event =
        tx.write(ca, () -> outbox.append("PAYMENT", paymentA, 1, "WORKSPACE_INBOX_TEST", 1, "{}"));
    UUID own = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    try (var connection = owner()) {
      sql(
          connection,
          "INSERT INTO organization_memberships(id,organization_id,user_id,role) VALUES(?,?,?,'VIEWER')",
          UUID.randomUUID(),
          a,
          bob);
      sql(
          connection,
          "INSERT INTO notifications(id,organization_id,environment,recipient_id,event_id,message) VALUES(?,?,'SANDBOX',?,?,'Own inbox'),(?,?,'SANDBOX',?,?,'Another recipient')",
          own,
          a,
          alice,
          event,
          other,
          a,
          bob,
          event);
    }
    var inbox = ExecutionContexts.call(ca, () -> notificationQueries.page(null));
    assertEquals(List.of(own), inbox.items().stream().map(row -> row.id()).toList());
    assertFalse(ExecutionContexts.call(ca, () -> notificationQueries.markRead(other).found()));
    assertTrue(ExecutionContexts.call(ca, () -> notificationQueries.markRead(own).found()));
    var bobInA = context(bob, a, Environment.SANDBOX, OrganizationRole.VIEWER);
    assertEquals(
        List.of(other),
        ExecutionContexts.call(bobInA, () -> notificationQueries.page(null)).items().stream()
            .map(row -> row.id())
            .toList());
    var recipientCursor =
        ExecutionContexts.call(
            ca,
            () ->
                com.safostudio.payment.shared.cursor.ScopedCursorCodec.encode(
                    "notifications:" + alice, Instant.now(), own));
    assertThrows(
        BusinessException.class,
        () -> ExecutionContexts.call(bobInA, () -> notificationQueries.page(recipientCursor)));
    assertTrue(ExecutionContexts.call(cb, () -> notificationQueries.page(null)).items().isEmpty());
  }

  private ExecutionContext ca, cb;

  @Test
  void workspaceInboxPaginationKeepsEqualTimestampRowsAndRejectsForeignCursors() throws Exception {
    var events =
        tx.write(
            ca,
            () ->
                java.util.stream.IntStream.range(0, 51)
                    .mapToObj(
                        i ->
                            outbox.append(
                                "PAYMENT", paymentA, i + 1, "WORKSPACE_INBOX_PAGE_TEST", 1, "{}"))
                    .toList());
    var expected = new java.util.HashSet<UUID>();
    try (var connection = owner()) {
      sql(
          connection,
          "INSERT INTO organization_memberships(id,organization_id,user_id,role) VALUES(?,?,?,'VIEWER')",
          UUID.randomUUID(),
          a,
          bob);
      for (var event : events) {
        UUID own = UUID.randomUUID();
        expected.add(own);
        sql(
            connection,
            "INSERT INTO notifications(id,organization_id,environment,recipient_id,event_id,message,created_at) VALUES(?,?,'SANDBOX',?,?,'Own page','2026-12-03T00:00:00Z'),(?,?,'SANDBOX',?,?,'Other recipient','2026-12-03T00:00:00Z')",
            own,
            a,
            alice,
            event,
            UUID.randomUUID(),
            a,
            bob,
            event);
      }
    }
    var first = ExecutionContexts.call(ca, () -> notificationQueries.page(null));
    assertEquals(50, first.items().size());
    assertTrue(first.hasMore());
    assertNotNull(first.nextCursor());
    var next = ExecutionContexts.call(ca, () -> notificationQueries.page(first.nextCursor()));
    assertEquals(1, next.items().size());
    assertFalse(next.hasMore());
    assertNull(next.nextCursor());
    var received = new java.util.HashSet<UUID>();
    first.items().forEach(row -> assertTrue(received.add(row.id())));
    next.items().forEach(row -> assertTrue(received.add(row.id())));
    assertEquals(expected, received);
    var bobInA = context(bob, a, Environment.SANDBOX, OrganizationRole.VIEWER);
    assertThrows(
        BusinessException.class,
        () -> ExecutionContexts.call(bobInA, () -> notificationQueries.page(first.nextCursor())));
    assertThrows(
        BusinessException.class,
        () -> ExecutionContexts.call(cb, () -> notificationQueries.page(first.nextCursor())));
  }

  @BeforeEach
  void fixture() throws Exception {
    alice = UUID.randomUUID();
    bob = UUID.randomUUID();
    a = UUID.randomUUID();
    b = UUID.randomUUID();
    bindingA = UUID.randomUUID();
    bindingB = UUID.randomUUID();
    service = UUID.randomUUID();
    grant = UUID.randomUUID();
    try (var c = owner()) {
      c.setAutoCommit(false);
      for (var id : List.of(alice, bob))
        sql(
            c,
            "INSERT INTO users(id,email,first_name,last_name,status,email_verified_at) VALUES(?,?,'Scope','Fixture','ACTIVE',now())",
            id,
            id + "@isolation.example");
      sql(
          c,
          "INSERT INTO organizations(id,name,created_by) VALUES(?,'Isolation A',?),(?,'Isolation B',?)",
          a,
          alice,
          b,
          bob);
      sql(
          c,
          "INSERT INTO organization_memberships(id,organization_id,user_id,role) VALUES(?,?,?,'OWNER'),(?,?,?,'OWNER')",
          UUID.randomUUID(),
          a,
          alice,
          UUID.randomUUID(),
          b,
          bob);
      sql(
          c,
          "INSERT INTO merchant_provider_accounts(id,organization_id,environment,platform_entity_id,provider_account_id) VALUES(?,?,'SANDBOX',?,?),(?,?,'SANDBOX',?,?)",
          bindingA,
          a,
          ENTITY,
          ROOT,
          bindingB,
          b,
          ENTITY,
          ROOT);
      sql(
          c,
          "INSERT INTO service_grants(id,scope_kind,scope_id,organization_id,environment,service_id,permissions,expires_at) VALUES(?,'ORGANIZATION',?,?,'SANDBOX',?,ARRAY['org:payment:create','org:payment:read','org:notification:deliver'],now()+interval '1 hour')",
          grant,
          a,
          a,
          service);
      sql(
          c,
          "INSERT INTO worker_assignments(login_role,service_id) VALUES('app_worker',?)",
          service);
      for (var org : List.of(a, b))
        sql(
            c,
            "INSERT INTO ledger_accounts(id,platform_entity_id,environment,currency,book_id,organization_id,code,account_kind) VALUES(?,?,'SANDBOX','USD',?,?,'AVAILABLE','MERCHANT_AVAILABLE')",
            UUID.randomUUID(),
            ENTITY,
            BOOK,
            org);
      c.commit();
    }
    ca = context(alice, a, Environment.SANDBOX);
    cb = context(bob, b, Environment.SANDBOX);
    paymentA = tx.write(ca, () -> payments.insert(bindingA, new BigDecimal("10.00"), "USD"));
    paymentB = tx.write(cb, () -> payments.insert(bindingB, new BigDecimal("20.00"), "USD"));
  }

  @AfterEach
  void cleanup() {
    assertNull(ExecutionContexts.current());
  }

  @Test
  void uuidBatchListAndCursorStayInOrganizationAndEnvironment() {
    tx.read(
        ca,
        () -> {
          assertTrue(payments.find(paymentB).isEmpty());
          assertEquals(
              List.of(paymentA),
              payments.findAll(List.of(paymentA, paymentB)).stream().map(p -> p.id()).toList());
          assertEquals(1, payments.page(20, null).size());
          return null;
        });
    var foreign =
        new DataScope.Cursor(
            new DataScope(Scope.ORGANIZATION, b, Environment.SANDBOX),
            "payments",
            Instant.now(),
            paymentB);
    assertThrows(AccessDeniedException.class, () -> tx.read(ca, () -> payments.page(20, foreign)));
    var wrongResource =
        new DataScope.Cursor(
            new DataScope(Scope.ORGANIZATION, a, Environment.SANDBOX),
            "audit",
            Instant.now(),
            paymentA);
    assertThrows(
        AccessDeniedException.class, () -> tx.read(ca, () -> payments.page(20, wrongResource)));
    tx.read(
        context(alice, a, Environment.LIVE),
        () -> {
          assertTrue(payments.page(20, null).isEmpty());
          return null;
        });
  }

  @Test
  void paymentInsertKeepsExecutionFieldsUnderDatabaseControl() {
    tx.read(
        ca,
        () -> {
          for (String column : List.of("status", "version", "created_at", "updated_at")) {
            assertFalse(
                jdbc.queryForObject(
                    "SELECT has_column_privilege(current_user, 'payments', ?, 'INSERT')",
                    Boolean.class,
                    column),
                column);
          }
          var payment = payments.find(paymentA).orElseThrow();
          assertEquals("CREATED", payment.status());
          assertEquals(0, payment.version());
          return null;
        });
  }

  @Test
  void paymentIntentRejectsFractionalMinorUnitsBeforePersistence() {
    assertThrows(
        BusinessException.class,
        () -> tx.write(ca, () -> payments.insert(bindingA, new BigDecimal("1.001"), "USD")));
    assertEquals(
        List.of(paymentA),
        tx.read(ca, () -> payments.page(10, null)).stream().map(Payment::id).toList());
  }

  @Test
  void compositeKeysRejectForeignBindingAndParentEvenWithValidLocalScope() {
    assertThrows(
        AccessDeniedException.class,
        () -> tx.write(ca, () -> payments.insert(bindingB, BigDecimal.ONE, "USD")));
    assertSqlState(
        "23503",
        () ->
            tx.write(
                ca,
                () -> {
                  jdbc.update(
                      "INSERT INTO payments(id,organization_id,environment,merchant_provider_account_id,platform_entity_id,provider_account_id,amount,currency) VALUES(?,?,'SANDBOX',?,?,?,1,'USD')",
                      UUID.randomUUID(),
                      a,
                      bindingB,
                      ENTITY,
                      ROOT);
                  return null;
                }));
    assertSqlState(
        "23503",
        () ->
            tx.write(
                context(alice, a, Environment.LIVE),
                () -> {
                  jdbc.update(
                      "INSERT INTO payments(id,organization_id,environment,merchant_provider_account_id,platform_entity_id,provider_account_id,amount,currency) VALUES(?,?,'LIVE',?,?,?,1,'USD')",
                      UUID.randomUUID(),
                      a,
                      bindingA,
                      ENTITY,
                      ROOT);
                  return null;
                }));
    assertSqlState(
        "42501",
        () ->
            tx.write(
                ca,
                () -> {
                  jdbc.update(
                      "INSERT INTO refunds(id,organization_id,environment,payment_id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency,amount) VALUES(?,?,'SANDBOX',?,?,?,?,'USD',1)",
                      UUID.randomUUID(),
                      a,
                      paymentB,
                      bindingA,
                      ENTITY,
                      ROOT);
                  return null;
                }));
    tx.write(
        ca,
        () -> {
          assertTrue(refunds.forPayment(paymentA, null, 51).isEmpty());
          assertTrue(refunds.forPayment(paymentB, null, 51).isEmpty());
          return null;
        });
  }

  @Test
  void idempotencyIncludesOrganizationEnvironmentOperationAndFingerprint() {
    String key = "same-key";
    String hash = "a".repeat(64);
    for (var c : List.of(ca, cb, context(alice, a, Environment.LIVE)))
      tx.write(
          c,
          () -> {
            assertTrue(keys.reserve("payment:create", key, hash, Instant.now().plusSeconds(600)));
            assertFalse(
                keys.reserve(
                    "payment:create", key, "b".repeat(64), Instant.now().plusSeconds(600)));
            assertFalse(keys.complete("payment:create", key, "b".repeat(64), "{}"));
            assertTrue(
                keys.complete(
                    "payment:create", key, hash, "{\"id\":\"" + c.organizationId() + "\"}"));
            assertTrue(keys.reserve("refund:request", key, hash, Instant.now().plusSeconds(600)));
            assertTrue(
                keys.find("payment:create", key)
                    .orElseThrow()
                    .response()
                    .contains(c.organizationId().toString()));
            assertEquals(0, keys.deleteExpired(Instant.now()));
            return null;
          });
    var finance = context(alice, a, Environment.SANDBOX, OrganizationRole.FINANCE);
    assertSqlState(
        "42501",
        () ->
            tx.write(
                finance,
                () ->
                    keys.reserve(
                        "payment:create", "not-authorized", hash, Instant.now().plusSeconds(600))));
    tx.write(
        finance,
        () -> {
          assertTrue(
              keys.reserve(
                  "refund:request", "finance-request", hash, Instant.now().plusSeconds(600)));
          return null;
        });
  }

  @Test
  void routingCrudUsesScopeAndVersionAndCannotReparent() {
    var id = tx.write(ca, () -> routing.insert(bindingA, "CARD", "USD", 10));
    tx.write(
        cb,
        () -> {
          assertTrue(routing.list("CARD", "USD").isEmpty());
          assertFalse(routing.update(id, 0, 1, true));
          assertFalse(routing.delete(id, 0));
          return null;
        });
    tx.write(
        ca,
        () -> {
          assertTrue(routing.update(id, 0, 20, true));
          assertFalse(routing.update(id, 0, 1, true));
          assertEquals(1, routing.list("CARD", "USD").size());
          return null;
        });
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                ca,
                () -> {
                  jdbc.update("UPDATE routing_rules SET organization_id=? WHERE id=?", b, id);
                  return null;
                }));
    tx.write(
        ca,
        () -> {
          assertTrue(routing.delete(id, 1));
          assertTrue(routing.list("CARD", "USD").isEmpty());
          return null;
        });
  }

  @Test
  void noContextCannotReadBusinessRowsAndCannotClaimOrReadSecrets() {
    new TransactionTemplate(manager)
        .executeWithoutResult(
            status -> {
              jdbc.queryForObject(
                  "SELECT set_config('app.role','ADMIN,SUPPORT',true)", String.class);
              for (String table :
                  List.of(
                      "payments",
                      "refunds",
                      "routing_rules",
                      "outbox_events",
                      "worker_tasks",
                      "audit_log",
                      "notifications",
                      "users",
                      "platform_user_roles",
                      "merchant_accounts",
                      "fees",
                      "fee_agreements",
                      "provider_accounts",
                      "books",
                      "ledger_accounts"))
                assertEquals(
                    0, jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class), table);
            });
    assertThrows(
        DataAccessException.class,
        () ->
            new TransactionTemplate(manager)
                .execute(s -> jdbc.queryForList("SELECT * FROM provider_credentials")));
    assertThrows(
        DataAccessException.class,
        () ->
            new TransactionTemplate(manager)
                .execute(s -> jdbc.queryForList("SELECT * FROM service_grants")));
    assertThrows(
        DataAccessException.class,
        () ->
            new TransactionTemplate(manager)
                .execute(
                    s ->
                        jdbc.queryForList(
                            "SELECT * FROM claim_worker_task(?,'SAGA',60)", service)));
  }

  @Test
  void canonicalBookIsPlatformOnlyAndMerchantProjectionContainsOnlyOwnAttribution()
      throws Exception {
    tx.read(
        ca,
        () -> {
          assertEquals(1, accounts.merchantAccounts().size());
          assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM books", Integer.class));
          assertEquals(
              0, jdbc.queryForObject("SELECT count(*) FROM ledger_accounts", Integer.class));
          return null;
        });
    assertThrows(
        AccessDeniedException.class, () -> tx.read(ca, () -> providers.platformAccounts()));
    try (var c = owner()) {
      sql(
          c,
          "INSERT INTO platform_user_roles(user_id,role) VALUES(?,'PLATFORM_FINANCE'),(?,'PLATFORM_ADMIN')",
          alice,
          bob);
    }
    var finance = platform(alice, "platform:treasury:read");
    tx.read(
        finance,
        () -> {
          assertEquals(2, accounts.books().size());
          assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM payments", Integer.class));
          return null;
        });
    var admin = platform(bob, "platform:provider_account:read");
    tx.read(
        admin,
        () -> {
          assertTrue(
              providers.platformAccounts().stream().anyMatch(account -> account.id().equals(ROOT)));
          assertTrue(accounts.books().isEmpty());
          assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM payments", Integer.class));
          return null;
        });
  }

  @Test
  void outboxAndBusinessWritesRollbackTogetherAndEventIdentityIsPermanent() {
    UUID aggregate = UUID.randomUUID();
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.write(
                ca,
                () -> {
                  payments.insert(bindingA, BigDecimal.ONE, "USD");
                  outbox.append("PAYMENT", aggregate, 1, "PAYMENT_CREATED", 1, "{}");
                  throw new IllegalStateException("rollback");
                }));
    tx.write(
        ca,
        () -> {
          assertEquals(1, payments.page(20, null).size());
          assertEquals(
              0,
              jdbc.queryForObject(
                  "SELECT count(*) FROM outbox_events WHERE aggregate_id=?",
                  Integer.class,
                  aggregate));
          outbox.append("PAYMENT", aggregate, 1, "PAYMENT_CREATED", 1, "{}");
          return null;
        });
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(ca, () -> outbox.append("PAYMENT", aggregate, 1, "PAYMENT_CREATED", 1, "{}")));
    UUID event =
        tx.write(ca, () -> outbox.append("PAYMENT", aggregate, 2, "PAYMENT_CREATED", 1, "{}"));
    tx.read(
        cb,
        () -> {
          assertTrue(outbox.find(event).isEmpty());
          return null;
        });
    assertSqlState(
        "23503",
        () ->
            tx.write(
                cb,
                () ->
                    tasks.enqueue("OUTBOX", "DELIVER", aggregate, event, grant, service, 1, "{}")));
  }

  @Test
  void workerClaimHasScopedEnvelopeAndFencingRejectsStaleCompletion() throws Exception {
    UUID task =
        tx.write(
            ca,
            () ->
                tasks.enqueue(
                    "SAGA",
                    "PAYMENT",
                    paymentA,
                    null,
                    grant,
                    service,
                    1,
                    "{\"payment\":\"" + paymentA + "\"}"));
    var queue = new WorkerClaims(new DriverManagerDataSource(DB, "app_worker", workerPassword));
    assertTrue(queue.claim(UUID.randomUUID(), "SAGA", 60).isEmpty());
    var first = queue.claim(service, "SAGA", 60).orElseThrow();
    assertEquals(task, first.taskId());
    assertEquals(a, first.scope().id());
    tx.read(
        first.execution(),
        () -> {
          assertEquals(paymentA, tasks.load(first).orElseThrow().aggregateId());
          assertTrue(payments.find(paymentB).isEmpty());
          return null;
        });
    try (var c = owner()) {
      sql(c, "UPDATE worker_tasks SET lease_until=now()-interval '1 second' WHERE id=?", task);
    }
    var second = queue.claim(service, "SAGA", 60).orElseThrow();
    assertEquals(first.fence() + 1, second.fence());
    assertNotEquals(first.token(), second.token());
    tx.write(
        first.execution(),
        () -> {
          assertFalse(tasks.lock(first));
          assertFalse(tasks.complete(first));
          return null;
        });
    tx.write(
        second.execution(),
        () -> {
          assertTrue(tasks.lock(second));
          assertTrue(tasks.complete(second));
          return null;
        });
    assertTrue(queue.claim(service, "SAGA", 60).isEmpty());
    try (var c = DriverManager.getConnection(DB, "app_worker", workerPassword);
        var statement = c.createStatement()) {
      assertThrows(SQLException.class, () -> statement.executeQuery("SELECT * FROM payments"));
    }
  }

  @Test
  void revokedGrantOrStaleMembershipInvalidatesStoredExecution() throws Exception {
    tx.write(ca, () -> tasks.enqueue("SAGA", "PAYMENT", paymentA, null, grant, service, 1, "{}"));
    WorkerLease lease =
        new WorkerClaims(new DriverManagerDataSource(DB, "app_worker", workerPassword))
            .claim(service, "SAGA", 60)
            .orElseThrow();
    try (var c = owner()) {
      sql(c, "UPDATE service_grants SET revoked_at=now(),version=version+1 WHERE id=?", grant);
    }
    tx.read(
        lease.execution(),
        () -> {
          assertTrue(tasks.load(lease).isEmpty());
          assertTrue(payments.page(20, null).isEmpty());
          return null;
        });
    try (var c = owner()) {
      sql(
          c,
          "UPDATE organization_memberships SET version=version+1 WHERE organization_id=? AND user_id=?",
          a,
          alice);
    }
    tx.read(
        ca,
        () -> {
          assertTrue(payments.page(20, null).isEmpty());
          return null;
        });
  }

  @Test
  void notificationRecipientIsIndependentOfOrganizationRole() throws Exception {
    UUID event = tx.write(ca, () -> outbox.append("PAYMENT", paymentA, 1, "CREATED", 1, "{}"));
    try (var c = owner()) {
      sql(
          c,
          "INSERT INTO organization_memberships(id,organization_id,user_id,role) VALUES(?,?,?,'VIEWER')",
          UUID.randomUUID(),
          a,
          bob);
      sql(
          c,
          "INSERT INTO notifications(id,organization_id,environment,recipient_id,event_id,message) VALUES(?,?,'SANDBOX',?,?,'Alice only')",
          UUID.randomUUID(),
          a,
          alice,
          event);
    }
    tx.write(
        ca,
        () -> {
          var rows = notifications.page(20, null);
          assertEquals(1, rows.size());
          assertTrue(notifications.markRead(rows.getFirst().id()).found());
          return null;
        });
    tx.read(
        context(bob, a, Environment.SANDBOX, OrganizationRole.VIEWER),
        () -> {
          assertTrue(notifications.page(20, null).isEmpty());
          return null;
        });
    tx.read(
        cb,
        () -> {
          assertTrue(notifications.page(20, null).isEmpty());
          return null;
        });
  }

  @Test
  void grantsDoNotIncludeFlywayDdlOrMutableFinancialHistory() {
    tx.read(
        ca,
        () -> {
          for (String table :
              List.of("flyway_schema_history", "provider_credentials", "service_grants"))
            assertFalse(
                jdbc.queryForObject(
                    "SELECT has_table_privilege(current_user,?,'INSERT,UPDATE,DELETE')",
                    Boolean.class,
                    table));
          for (String table : List.of("audit_log", "outbox_events", "fees"))
            assertFalse(
                jdbc.queryForObject(
                    "SELECT has_table_privilege(current_user,?,'UPDATE,DELETE')",
                    Boolean.class,
                    table));
          assertFalse(
              jdbc.queryForObject(
                  "SELECT has_schema_privilege(current_user,'public','CREATE')", Boolean.class));
          return null;
        });
  }

  @Test
  void verificationTokensAreSingleUseAndSupersededTokensAreRevoked() throws Exception {
    try (var c = owner()) {
      sql(c, "UPDATE users SET email_verified_at=NULL WHERE id=?", alice);
    }
    var first =
        identityTokens.issue(alice + "@isolation.example", Purpose.VERIFY_EMAIL).orElseThrow();
    var second =
        identityTokens.issue(alice + "@isolation.example", Purpose.VERIFY_EMAIL).orElseThrow();
    assertThrows(BusinessException.class, () -> identityTokens.verify(first.token()));
    identityTokens.verify(second.token());
    assertThrows(BusinessException.class, () -> identityTokens.verify(second.token()));
    assertTrue(identityTokens.issue(alice + "@isolation.example", Purpose.VERIFY_EMAIL).isEmpty());
    assertTrue(
        identityTokens
            .issue(UUID.randomUUID() + "@unknown.example", Purpose.VERIFY_EMAIL)
            .isEmpty());
    tx.read(
        ca,
        () -> {
          assertEquals(1, payments.page(20, null).size());
          return null;
        });
  }

  @Test
  void passwordResetInvalidatesStoredExecutionAndExpiredTokensDoNotReset() throws Exception {
    var first =
        identityTokens.issue(alice + "@isolation.example", Purpose.RESET_PASSWORD).orElseThrow();
    try (var c = owner()) {
      sql(
          c,
          "UPDATE identity_tokens SET expires_at=now()-interval '1 second' WHERE user_id=?",
          alice);
    }
    assertThrows(
        BusinessException.class, () -> identityTokens.reset(first.token(), "Replacement-password"));
    var second =
        identityTokens.issue(alice + "@isolation.example", Purpose.RESET_PASSWORD).orElseThrow();
    identityTokens.reset(second.token(), "Replacement-password");
    assertThrows(
        BusinessException.class,
        () -> identityTokens.reset(second.token(), "Replacement-password"));
    tx.read(
        ca,
        () -> {
          assertTrue(payments.page(20, null).isEmpty());
          return null;
        });
    assertThrows(
        DataAccessException.class,
        () ->
            new TransactionTemplate(manager)
                .execute(s -> jdbc.queryForList("SELECT * FROM identity_tokens")));
  }

  @Test
  void workerRetryIsFencedAndExpiredGrantsCannotClaim() throws Exception {
    UUID task =
        tx.write(
            ca, () -> tasks.enqueue("SAGA", "PAYMENT", paymentA, null, grant, service, 1, "{}"));
    var queue = new WorkerClaims(new DriverManagerDataSource(DB, "app_worker", workerPassword));
    var lease = queue.claim(service, "SAGA", 60).orElseThrow();
    tx.write(
        lease.execution(),
        () -> {
          assertTrue(tasks.retry(lease, Instant.now().plusSeconds(30), 5, "TRANSIENT_ERROR"));
          return null;
        });
    tx.write(
        lease.execution(),
        () -> {
          assertFalse(tasks.complete(lease));
          return null;
        });
    assertTrue(queue.claim(service, "SAGA", 60).isEmpty());
    try (var c = owner()) {
      sql(c, "UPDATE worker_tasks SET next_attempt_at=now() WHERE id=?", task);
      sql(c, "UPDATE service_grants SET expires_at=now()-interval '1 second' WHERE id=?", grant);
    }
    assertTrue(queue.claim(service, "SAGA", 60).isEmpty());
  }

  @Test
  void savepointRollbackKeepsScopeAndNextTransactionClearsAllAuthority() {
    tx.write(
        ca,
        () ->
            jdbc.execute(
                (ConnectionCallback<Void>)
                    connection -> {
                      var point = connection.setSavepoint();
                      routing.insert(bindingA, "CARD", "USD", 1);
                      connection.rollback(point);
                      connection.releaseSavepoint(point);
                      assertTrue(routing.list("CARD", "USD").isEmpty());
                      assertTrue(payments.find(paymentB).isEmpty());
                      assertEquals(
                          a.toString(),
                          jdbc.queryForObject(
                              "SELECT current_setting('app.organization_id')", String.class));
                      assertThrows(
                          SQLException.class,
                          () ->
                              ExecutionContexts.callChecked(
                                  cb, () -> connection.prepareStatement("SELECT 1")));
                      assertEquals(1, payments.page(20, null).size());
                      return null;
                    }));
    tx.read(
        cb,
        () -> {
          assertEquals(1, payments.page(20, null).size());
          assertTrue(payments.find(paymentA).isEmpty());
          return null;
        });
    new TransactionTemplate(manager)
        .executeWithoutResult(
            status -> {
              for (String setting :
                  List.of(
                      "app.organization_id",
                      "app.platform_entity_id",
                      "app.actor_id",
                      "app.service_grant_id",
                      "app.authorization_version",
                      "app.authentication_version"))
                assertEquals(
                    "", jdbc.queryForObject("SELECT current_setting(?)", String.class, setting));
              assertEquals(
                  "[]",
                  jdbc.queryForObject("SELECT current_setting('app.permissions')", String.class));
              assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM payments", Integer.class));
            });
  }

  @Test
  void readOnlyTenantCannotWriteAndMockAccountCannotBeBoundToLive() throws Exception {
    try (var c = owner()) {
      sql(
          c,
          "INSERT INTO organization_memberships(id,organization_id,user_id,role) VALUES(?,?,?,'VIEWER')",
          UUID.randomUUID(),
          a,
          bob);
      var error =
          assertThrows(
              SQLException.class,
              () ->
                  sql(
                      c,
                      "INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region) VALUES(?,?,'LIVE','10000000-0000-0000-0000-000000000002',true,'LOCAL')",
                      UUID.randomUUID(),
                      ENTITY));
      assertEquals("23514", error.getSQLState());
    }
    var viewer =
        new ExecutionContext(
            Scope.ORGANIZATION,
            Actor.USER,
            bob,
            bob + "@isolation.example",
            0,
            a,
            null,
            Environment.SANDBOX,
            OrganizationRole.VIEWER.permissions(Environment.SANDBOX),
            0,
            "viewer",
            null,
            null,
            null,
            null,
            Instant.now());
    tx.read(
        viewer,
        () -> {
          assertEquals(1, payments.page(20, null).size());
          return null;
        });
    assertSqlState(
        "42501",
        () ->
            tx.write(
                viewer,
                () -> {
                  jdbc.update(
                      "INSERT INTO routing_rules(id,organization_id,environment,merchant_provider_account_id,method,currency,priority) VALUES(?,?,'SANDBOX',?,'CARD','USD',1)",
                      UUID.randomUUID(),
                      a,
                      bindingA);
                  return null;
                }));
    assertSqlState(
        "42501",
        () ->
            tx.write(
                viewer,
                () -> {
                  jdbc.update(
                      "INSERT INTO payments(id,organization_id,environment,merchant_provider_account_id,platform_entity_id,provider_account_id,amount,currency) VALUES(?,?,'SANDBOX',?,?,?,1,'USD')",
                      UUID.randomUUID(),
                      a,
                      bindingA,
                      ENTITY,
                      ROOT);
                  return null;
                }));
  }

  @Test
  void feesAuditAndNotificationDeliveryHaveNoCrossTenantFallback() throws Exception {
    UUID pricing = UUID.randomUUID();
    UUID agreement = UUID.randomUUID();
    try (var c = owner()) {
      sql(
          c,
          "INSERT INTO pricing_policies(id,platform_entity_id,environment,code) VALUES(?,?,'SANDBOX',?)",
          pricing,
          ENTITY,
          pricing.toString());
      sql(
          c,
          "INSERT INTO fee_agreements(id,organization_id,environment,platform_entity_id,pricing_policy_id,currency,fixed_amount,percentage) VALUES(?,?,'SANDBOX',?,?,'USD',1,0)",
          agreement,
          a,
          ENTITY,
          pricing);
      var error =
          assertThrows(
              SQLException.class,
              () ->
                  sql(
                      c,
                      "INSERT INTO fees(id,organization_id,environment,platform_entity_id,payment_id,agreement_id,currency,amount,rule_snapshot) VALUES(?,?,'SANDBOX',?,?,?,'EUR',1,'{}')",
                      UUID.randomUUID(),
                      a,
                      ENTITY,
                      paymentA,
                      agreement));
      assertEquals("23503", error.getSQLState());
      sql(
          c,
          "INSERT INTO fees(id,organization_id,environment,platform_entity_id,payment_id,agreement_id,currency,amount,rule_snapshot) VALUES(?,?,'SANDBOX',?,?,?,'USD',1,'{}')",
          UUID.randomUUID(),
          a,
          ENTITY,
          paymentA,
          agreement);
    }
    tx.write(
        ca,
        () -> {
          auditWriter.recordOrganization(
              a, paymentA, "FIXTURE", alice, "Created", ca.correlationId());
          return null;
        });
    tx.read(
        ca,
        () -> {
          assertEquals(1, fees.forPayment(paymentA).size());
          assertEquals(1, fees.agreements("USD").size());
          assertEquals(1, audit.page(20, null).size());
          return null;
        });
    tx.read(
        cb,
        () -> {
          assertTrue(fees.forPayment(paymentA).isEmpty());
          assertTrue(fees.agreements("USD").isEmpty());
          assertTrue(audit.page(20, null).isEmpty());
          return null;
        });
    UUID event = tx.write(ca, () -> outbox.append("PAYMENT", paymentA, 0, "DELIVERY", 1, "{}"));
    tx.write(
        ca, () -> tasks.enqueue("OUTBOX", "DELIVER", paymentA, event, grant, service, 1, "{}"));
    var lease =
        new WorkerClaims(new DriverManagerDataSource(DB, "app_worker", workerPassword))
            .claim(service, "OUTBOX", 60)
            .orElseThrow();
    tx.write(
        lease.execution(),
        () -> {
          assertTrue(tasks.lock(lease));
          outbox.append("PAYMENT", paymentA, 1, "PAYMENT_CAPTURE_CONFIRMED", 1, "{}");
          assertTrue(notifications.page(20, null).isEmpty());
          assertTrue(tasks.complete(lease));
          return null;
        });
    assertEquals("IGNORED", processNotification());
    assertEquals("DONE", processNotification());
    tx.read(
        ca,
        () -> {
          assertEquals(1, notifications.page(20, null).size());
          return null;
        });
    assertSqlState(
        "42501",
        () ->
            tx.write(
                cb,
                () ->
                    jdbc.queryForObject("SELECT process_notification(?)", String.class, service)));
    assertSqlState(
        "42501",
        () ->
            tx.write(
                context(alice, a, Environment.LIVE),
                () -> {
                  jdbc.update(
                      "INSERT INTO refunds(id,organization_id,environment,payment_id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency,amount) VALUES(?,?,'LIVE',?,?,?,?,'USD',1)",
                      UUID.randomUUID(),
                      a,
                      paymentA,
                      bindingA,
                      ENTITY,
                      ROOT);
                  return null;
                }));
  }

  private ExecutionContext platform(UUID actor, String permission) {
    return new ExecutionContext(
        Scope.PLATFORM,
        Actor.USER,
        actor,
        actor + "@isolation.example",
        0,
        null,
        ENTITY,
        Environment.SANDBOX,
        Set.of(permission),
        0,
        "test-platform",
        null,
        null,
        null,
        null,
        Instant.now());
  }

  private static ExecutionContext context(UUID actor, UUID org, Environment environment) {
    return context(actor, org, environment, OrganizationRole.OWNER);
  }

  private static ExecutionContext context(
      UUID actor, UUID org, Environment environment, OrganizationRole role) {
    return new ExecutionContext(
        Scope.ORGANIZATION,
        Actor.USER,
        actor,
        actor + "@isolation.example",
        0,
        org,
        null,
        environment,
        role.permissions(Environment.SANDBOX),
        0,
        "test-" + UUID.randomUUID(),
        null,
        null,
        null,
        null,
        Instant.now());
  }

  private Connection owner() throws SQLException {
    return DriverManager.getConnection(DB, ownerUser, ownerPassword);
  }

  private String processNotification() {
    var worker = new JdbcTemplate(new DriverManagerDataSource(DB, "app_worker", workerPassword));
    return worker.queryForObject("SELECT process_notification(?)", String.class, service);
  }

  @Test
  void notificationReplayRejectsContentChanges() throws Exception {
    UUID event =
        tx.write(
            ca,
            () ->
                outbox.append(
                    "REFUND",
                    UUID.randomUUID(),
                    1,
                    "REFUND_REQUESTED",
                    1,
                    "{\"providerMessage\":\"sensitive\"}"));
    try (var c = owner()) {
      assertEquals("DONE", processNotification());
      assertEquals(
          "A refund was requested.",
          tx.read(ca, () -> notifications.page(20, null)).getFirst().message());
      sql(c, "UPDATE notification_dispatch SET state='PENDING' WHERE event_id=?", event);
      assertEquals("DONE", processNotification());
      assertEquals(1, tx.read(ca, () -> notifications.page(20, null)).size());
      sql(c, "UPDATE notifications SET message='Previous template' WHERE event_id=?", event);
      sql(c, "UPDATE notification_dispatch SET state='PENDING' WHERE event_id=?", event);
      assertEquals("DEAD", processNotification());
    }
  }

  @Test
  void securityAndMembershipEventsOnlyReachAuthorizedRecipientsAfterCommit() throws Exception {
    try (var c = owner()) {
      sql(
          c,
          "INSERT INTO organization_memberships(id,organization_id,user_id,role) VALUES(?,?,?,'ADMIN')",
          UUID.randomUUID(),
          a,
          bob);
      c.setAutoCommit(false);
      for (String action : List.of("MEMBERSHIP_CHANGED", "MERCHANT_API_KEY_REVOKED")) {
        sql(
            c,
            "INSERT INTO audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id) VALUES(?,'ORGANIZATION',?,?,'SANDBOX',?,?,'Sensitive audit details','USER',?,'test')",
            UUID.randomUUID(),
            a,
            a,
            UUID.randomUUID(),
            action,
            alice);
      }
      assertEquals("IDLE", processNotification());
      c.commit();
      assertEquals("DONE", processNotification());
      assertEquals("DONE", processNotification());
      assertEquals(2, tx.read(ca, () -> notifications.page(20, null)).size());
      var admin = context(bob, a, Environment.SANDBOX, OrganizationRole.ADMIN);
      assertEquals(
          List.of("An organization membership changed."),
          tx.read(admin, () -> notifications.page(20, null)).stream()
              .map(row -> row.message())
              .toList());
    }
  }

  @Test
  void notificationRetriesAfterTransientRecipientLock() throws Exception {
    UUID event =
        tx.write(
            ca, () -> outbox.append("REFUND", UUID.randomUUID(), 1, "REFUND_REQUESTED", 1, "{}"));
    try (var c = owner();
        var worker = DriverManager.getConnection(DB, "app_worker", workerPassword)) {
      c.setAutoCommit(false);
      sql(c, "UPDATE organization_memberships SET updated_at=now() WHERE organization_id=?", a);
      sql(worker, "SET lock_timeout='100ms'");
      try (var stmt = worker.prepareStatement("SELECT process_notification(?)")) {
        stmt.setObject(1, service);
        try (var rows = stmt.executeQuery()) {
          rows.next();
          assertEquals("PENDING", rows.getString(1));
        }
      }
      c.rollback();
      assertTrue(tx.read(ca, () -> notifications.page(20, null)).isEmpty());
      assertEquals(1, updateDueRetry(c, event));
      c.commit();
      assertEquals("DONE", processNotification());
      assertEquals(1, tx.read(ca, () -> notifications.page(20, null)).size());
    }
  }

  private int updateDueRetry(Connection c, UUID event) throws SQLException {
    try (var stmt =
        c.prepareStatement(
            "UPDATE notification_dispatch SET next_attempt_at=now() WHERE event_id=? AND failures=1 AND next_attempt_at>created_at AND error_code='DELIVERY_FAILED'")) {
      stmt.setObject(1, event);
      return stmt.executeUpdate();
    }
  }

  @Test
  void notificationDeliveryRechecksMembershipAndIgnoresUnknownVersions() throws Exception {
    try (var c = owner()) {
      sql(
          c,
          "INSERT INTO organization_memberships(id,organization_id,user_id,role) VALUES(?,?,?,'FINANCE')",
          UUID.randomUUID(),
          a,
          bob);
      tx.write(
          ca, () -> outbox.append("REFUND", UUID.randomUUID(), 1, "REFUND_REQUESTED", 1, "{}"));
      sql(
          c,
          "UPDATE organization_memberships SET status='REMOVED' WHERE organization_id=? AND user_id=?",
          a,
          bob);
      assertEquals("DONE", processNotification());
      tx.write(
          ca, () -> outbox.append("REFUND", UUID.randomUUID(), 1, "REFUND_REQUESTED", 2, "{}"));
      assertEquals("IGNORED", processNotification());
      tx.write(
          cb, () -> outbox.append("REFUND", UUID.randomUUID(), 1, "REFUND_REQUESTED", 1, "{}"));
      assertEquals("IDLE", processNotification());
      try (var stmt =
          c.prepareStatement(
              "SELECT count(*) FROM notifications WHERE organization_id=? AND recipient_id=?")) {
        stmt.setObject(1, a);
        stmt.setObject(2, bob);
        try (var rows = stmt.executeQuery()) {
          rows.next();
          assertEquals(0, rows.getInt(1));
        }
      }
    }
  }

  private static void sql(Connection c, String sql, Object... args) throws SQLException {
    try (var s = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      s.executeUpdate();
    }
  }

  private static void assertSqlState(
      String state, org.junit.jupiter.api.function.Executable action) {
    var error = assertThrows(DataAccessException.class, action);
    assertTrue(error.getMostSpecificCause() instanceof SQLException, error.toString());
    assertEquals(state, ((SQLException) error.getMostSpecificCause()).getSQLState());
  }
}
