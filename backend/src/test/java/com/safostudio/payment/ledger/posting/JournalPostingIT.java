package com.safostudio.payment.ledger.posting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.ledger.account.service.TenantAccountQuery;
import com.safostudio.payment.ledger.posting.domain.PostingPlan;
import com.safostudio.payment.ledger.posting.domain.PostingTemplates;
import com.safostudio.payment.ledger.posting.repository.JournalRepository;
import com.safostudio.payment.ledger.posting.service.JournalPostingService;
import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.rls.RlsDataSource;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Actor;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContext.Scope;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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

/** Source-only until explicitly run; all fixtures use payment_test, never payment_db. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "spring.config.location=classpath:application-access-test.yaml")
@ActiveProfiles("access-test")
class JournalPostingIT {
  @Value("${spring.flyway.url}")
  String database;

  @Value("${spring.flyway.user}")
  String ownerUser;

  @Value("${spring.flyway.password}")
  String ownerPassword;

  @Value("${spring.datasource.password}")
  String runtimePassword;

  @Autowired JournalPostingService postings;
  @Autowired JournalRepository journals;
  @Autowired TenantAccountQuery accounts;
  @Autowired ExecutionTransactions transactions;
  @Autowired JdbcTemplate runtime;

  private UUID entity, book, root, a, b, alice, bob, bindingA, bindingB, paymentA, paymentB;
  private UUID service, grant, captureA, fundingA, captureB, fundingB;
  private ExecutionContext executor, tenantA, tenantB;

  @BeforeEach
  void fixture() throws Exception {
    assertTrue(database.endsWith("/payment_test"));
    entity = UUID.randomUUID();
    book = UUID.randomUUID();
    root = UUID.randomUUID();
    a = UUID.randomUUID();
    b = UUID.randomUUID();
    alice = UUID.randomUUID();
    bob = UUID.randomUUID();
    bindingA = UUID.randomUUID();
    bindingB = UUID.randomUUID();
    paymentA = UUID.randomUUID();
    paymentB = UUID.randomUUID();
    service = UUID.randomUUID();
    grant = UUID.randomUUID();
    try (var c = owner()) {
      c.setAutoCommit(false);
      sql(c, "INSERT INTO platform_entities(id,name) VALUES(?,'Journal fixture')", entity);
      sql(
          c,
          "INSERT INTO books(id,platform_entity_id,environment,currency) VALUES(?,?,'SANDBOX','USD')",
          book,
          entity);
      sql(
          c,
          "INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region,status,sales_enabled) VALUES(?,?,'SANDBOX','10000000-0000-0000-0000-000000000002',true,'TEST','ACTIVE',true)",
          root,
          entity);
      for (var user : List.of(alice, bob))
        sql(
            c,
            "INSERT INTO users(id,email,first_name,last_name,status,email_verified_at) VALUES(?,?,'Journal','Fixture','ACTIVE',now())",
            user,
            user + "@journal.example");
      sql(
          c,
          "INSERT INTO organizations(id,name,created_by) VALUES(?,'Journal A',?),(?,'Journal B',?)",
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
          entity,
          root,
          bindingB,
          b,
          entity,
          root);
      sql(
          c,
          "INSERT INTO payments(id,organization_id,environment,merchant_provider_account_id,platform_entity_id,provider_account_id,amount,currency) VALUES(?,?,'SANDBOX',?,?,?,100,'USD'),(?,?,'SANDBOX',?,?,?,200,'USD')",
          paymentA,
          a,
          bindingA,
          entity,
          root,
          paymentB,
          b,
          bindingB,
          entity,
          root);
      sql(
          c,
          "INSERT INTO service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at) VALUES(?,'PLATFORM',?,?,'SANDBOX',?,ARRAY['platform:ledger:post'],now()+interval '1 hour')",
          grant,
          entity,
          entity,
          service);
      c.commit();
    }
    executor = serviceContext(entity, grant, Environment.SANDBOX);
    tenantA = tenant(alice, a);
    tenantB = tenant(bob, b);
    captureA = evidence(a, paymentA, "CAPTURE", 1);
    fundingA = evidence(a, paymentA, "FUNDING", 2);
    captureB = evidence(b, paymentB, "CAPTURE", 1);
    fundingB = evidence(b, paymentB, "FUNDING", 2);
  }

  @AfterEach
  void noLeakedContext() {
    assertNull(ExecutionContexts.current());
  }

  @Test
  void captureAndFundingPersistBalancedCanonicalBooksWithTemplateParity() {
    var capture = ExecutionContexts.call(executor, () -> postings.capture(captureA));
    var funding =
        ExecutionContexts.call(executor, () -> postings.funding(fundingA, usd("3"), usd("1")));
    var balances =
        ExecutionContexts.call(executor, () -> transactions.read(executor, journals::balances));
    amount("97", balance(balances, "PSP_AVAILABLE"));
    amount("0", balance(balances, "PSP_PENDING"));
    amount("96", balance(balances, "MERCHANT_AVAILABLE"));
    amount("0", balance(balances, "MERCHANT_PENDING"));
    amount("1", balance(balances, "FEE_INCOME"));
    assertEquals(
        root,
        balances.stream()
            .filter(r -> r.kind().equals("PSP_AVAILABLE"))
            .findFirst()
            .orElseThrow()
            .providerAccountId());
    assertEquals(2L, count("ledger_journals"));
    assertEquals(7L, count("ledger_entries"));
    assertEquals(
        2L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM audit_log WHERE platform_entity_id=? AND action LIKE 'LEDGER_%'",
                Long.class, entity));
    assertEquals(
        2L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM outbox_events WHERE platform_entity_id=? AND event_type='JOURNAL_POSTED'",
                Long.class,
                entity));
    var ref = new PostingPlan.Book(book, entity, Environment.SANDBOX, "USD");
    assertPlan(capture, PostingTemplates.capture(ref, a, "capture", usd("100")));
    assertPlan(
        funding, PostingTemplates.funding(ref, a, "funding", usd("100"), usd("3"), usd("1")));
  }

  @Test
  void sameEffectRetriesReturnOriginalJournalEvenWithAnotherEvidenceEvent() throws Exception {
    var original = ExecutionContexts.call(executor, () -> postings.capture(captureA));
    assertEquals(original, ExecutionContexts.call(executor, () -> postings.capture(captureA)));
    var duplicateEvidence = evidence(a, paymentA, "CAPTURE", 3);
    assertEquals(
        original, ExecutionContexts.call(executor, () -> postings.capture(duplicateEvidence)));
    var funded =
        ExecutionContexts.call(executor, () -> postings.funding(fundingA, usd("3"), usd("1")));
    assertEquals(
        funded,
        ExecutionContexts.call(
            executor, () -> postings.funding(fundingA, usd("3.00"), usd("1.00"))));
    assertEquals(2L, count("ledger_journals"));
    assertEquals(7L, count("ledger_entries"));
  }

  @Test
  void conflictingFundingCannotChangePreviouslyPostedFeesOrBalances() {
    ExecutionContexts.call(executor, () -> postings.capture(captureA));
    ExecutionContexts.call(executor, () -> postings.funding(fundingA, usd("3"), usd("1")));
    sqlState(
        "23505",
        () ->
            ExecutionContexts.call(executor, () -> postings.funding(fundingA, usd("4"), usd("1"))));
    assertEquals(2L, count("ledger_journals"));
    var rows = ExecutionContexts.call(tenantA, accounts::balances);
    amount(
        "96",
        rows.stream()
            .filter(r -> r.kind().equals("MERCHANT_AVAILABLE"))
            .findFirst()
            .orElseThrow()
            .amount());
  }

  @Test
  void rollbackRemovesEntriesAccountsAuditAndOutboxWithTheJournal() {
    assertThrows(
        IllegalStateException.class,
        () ->
            ExecutionContexts.call(
                executor,
                () ->
                    transactions.write(
                        executor,
                        () -> {
                          postings.capture(captureA);
                          throw new IllegalStateException("Simulated failure after posting");
                        })));
    assertEquals(0L, count("ledger_journals"));
    assertEquals(0L, count("ledger_entries"));
    assertEquals(0L, count("ledger_accounts"));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM audit_log WHERE platform_entity_id=?", Long.class, entity));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM outbox_events WHERE platform_entity_id=? AND event_type='JOURNAL_POSTED'",
                Long.class,
                entity));
    assertNotNull(ExecutionContexts.call(executor, () -> postings.capture(captureA)));
  }

  @Test
  void fundingRequiresCaptureAndMatchingCurrencyAndRawSqlPrecision() {
    sqlState("23514", () -> ExecutionContexts.call(executor, () -> postings.capture(fundingA)));
    sqlState(
        "23514",
        () ->
            ExecutionContexts.call(executor, () -> postings.funding(fundingA, usd("3"), usd("1"))));
    ExecutionContexts.call(executor, () -> postings.capture(captureA));
    sqlState(
        "23514",
        () ->
            ExecutionContexts.call(
                executor,
                () ->
                    postings.funding(fundingA, Money.parse("3", "EUR"), Money.parse("1", "EUR"))));
    sqlState(
        "23514",
        () ->
            transactions.write(
                executor,
                () ->
                    runtime.queryForObject(
                        "SELECT ledger_post_funding(?,'USD',0.001,1)", UUID.class, fundingA)));
    sqlState(
        "23514",
        () ->
            transactions.write(
                executor,
                () ->
                    runtime.queryForObject(
                        "SELECT ledger_post_funding(?,'USD',99,2)", UUID.class, fundingA)));
    sqlState(
        "23514",
        () ->
            transactions.write(
                executor,
                () ->
                    runtime.queryForObject(
                        "SELECT ledger_post_funding(?,'USD','NaN'::numeric,1)",
                        UUID.class,
                        fundingA)));
    assertEquals(1L, count("ledger_journals"));
  }

  @Test
  void tenantOwnerHumanPlatformAndMissingOrRevokedServiceGrantsCannotPost() {
    assertThrows(AccessDeniedException.class, () -> postings.capture(captureA));
    assertThrows(
        AccessDeniedException.class,
        () -> ExecutionContexts.call(tenantA, () -> postings.capture(captureA)));
    sqlState(
        "42501",
        () ->
            transactions.write(
                tenantA,
                () ->
                    runtime.queryForObject("SELECT ledger_post_capture(?)", UUID.class, captureA)));
    sqlState(
        "42501",
        () ->
            transactions.write(
                executor,
                () ->
                    runtime.queryForObject(
                        "SELECT ledger_post_event(?,'CAPTURE',NULL,0,0)", UUID.class, captureA)));
    var human =
        new ExecutionContext(
            Scope.PLATFORM,
            Actor.USER,
            alice,
            alice + "@journal.example",
            0,
            null,
            entity,
            Environment.SANDBOX,
            Set.of("platform:ledger:post"),
            0,
            "human",
            null,
            null,
            null,
            null,
            Instant.now());
    assertThrows(
        AccessDeniedException.class,
        () -> ExecutionContexts.call(human, () -> postings.capture(captureA)));
    sqlState(
        "42501",
        () ->
            transactions.write(
                human,
                () ->
                    runtime.queryForObject("SELECT ledger_post_capture(?)", UUID.class, captureA)));
    ExecutionContexts.call(executor, () -> postings.capture(captureA));
    ownerJdbc()
        .update("UPDATE service_grants SET revoked_at=now(),version=version+1 WHERE id=?", grant);
    sqlState("42501", () -> ExecutionContexts.call(executor, () -> postings.capture(captureA)));
    assertEquals(1L, count("ledger_journals"));
  }

  @Test
  void staleGrantVersionAndForeignEntityOrEnvironmentAreRejected() {
    ownerJdbc().update("UPDATE service_grants SET version=1 WHERE id=?", grant);
    sqlState("42501", () -> ExecutionContexts.call(executor, () -> postings.capture(captureA)));
    ownerJdbc().update("UPDATE service_grants SET version=0 WHERE id=?", grant);
    var foreignEntity = UUID.randomUUID();
    var foreignGrant = UUID.randomUUID();
    ownerJdbc()
        .update("INSERT INTO platform_entities(id,name) VALUES(?,'Other entity')", foreignEntity);
    ownerJdbc()
        .update(
            "INSERT INTO service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at) VALUES(?,'PLATFORM',?,?,'SANDBOX',?,ARRAY['platform:ledger:post'],now()+interval '1 hour')",
            foreignGrant,
            foreignEntity,
            foreignEntity,
            service);
    var foreign = serviceContext(foreignEntity, foreignGrant, Environment.SANDBOX);
    sqlState("42501", () -> ExecutionContexts.call(foreign, () -> postings.capture(captureA)));
    ownerJdbc().update("UPDATE service_grants SET environment='LIVE' WHERE id=?", grant);
    var live = serviceContext(entity, grant, Environment.LIVE);
    sqlState("23514", () -> ExecutionContexts.call(live, () -> postings.capture(captureA)));
    assertEquals(0L, count("ledger_journals"));
  }

  @Test
  void expiredGrantCannotCreateAnEffect() {
    ownerJdbc()
        .update("UPDATE service_grants SET expires_at=now()-interval '1 second' WHERE id=?", grant);
    sqlState("42501", () -> ExecutionContexts.call(executor, () -> postings.capture(captureA)));
    assertEquals(0L, count("ledger_journals"));
  }

  @Test
  void deferredConstraintRejectsACommittedJournalWithoutBalancedEntries() throws Exception {
    try (var c = owner()) {
      c.setAutoCommit(false);
      rawJournal(c, UUID.randomUUID());
      var error = assertThrows(SQLException.class, c::commit);
      assertEquals("23514", error.getSQLState());
      c.rollback();
    }
    assertEquals(0L, count("ledger_journals"));
  }

  @Test
  void entryAttributionRejectsARealAccountBelongingToAnotherOrganization() throws Exception {
    ExecutionContexts.call(executor, () -> postings.capture(captureB));
    var foreignAccount =
        ownerJdbc()
            .queryForObject(
                "SELECT id FROM ledger_accounts WHERE book_id=? AND organization_id=? AND account_kind='MERCHANT_PENDING'",
                UUID.class,
                book,
                b);
    try (var c = owner()) {
      c.setAutoCommit(false);
      var journal = UUID.randomUUID();
      rawJournal(c, journal);
      var error =
          assertThrows(
              SQLException.class,
              () ->
                  sql(
                      c,
                      "INSERT INTO ledger_entries(journal_id,line_no,platform_entity_id,environment,currency,book_id,account_id,organization_id,side,amount) VALUES(?,1,?,'SANDBOX','USD',?,?,?,'CREDIT',100)",
                      journal,
                      entity,
                      book,
                      foreignAccount,
                      b));
      assertEquals("23514", error.getSQLState());
      c.rollback();
    }
    assertEquals(1L, count("ledger_journals"));
  }

  @Test
  void sharedProviderAssetsNeverAppearInAnotherOrganizationsRebuiltProjection() {
    ExecutionContexts.call(executor, () -> postings.capture(captureA));
    ExecutionContexts.call(executor, () -> postings.capture(captureB));
    ExecutionContexts.call(executor, () -> postings.funding(fundingA, usd("3"), usd("1")));
    ExecutionContexts.call(executor, () -> postings.funding(fundingB, usd("4"), usd("1")));
    var ownA = ExecutionContexts.call(tenantA, accounts::balances);
    var ownB = ExecutionContexts.call(tenantB, accounts::balances);
    assertTrue(ownA.stream().allMatch(r -> r.kind().startsWith("MERCHANT_")));
    assertTrue(
        ownB.stream().noneMatch(r -> ownA.stream().anyMatch(other -> other.id().equals(r.id()))));
    amount(
        "96",
        ownA.stream()
            .filter(r -> r.kind().equals("MERCHANT_AVAILABLE"))
            .findFirst()
            .orElseThrow()
            .amount());
    amount(
        "195",
        ownB.stream()
            .filter(r -> r.kind().equals("MERCHANT_AVAILABLE"))
            .findFirst()
            .orElseThrow()
            .amount());
    assertTrue(ownA.stream().allMatch(r -> r.asOf() != null && r.lastPostedAt() != null));
    var platform =
        ExecutionContexts.call(executor, () -> transactions.read(executor, journals::balances));
    amount("293", balance(platform, "PSP_AVAILABLE"));
    assertEquals(1L, platform.stream().filter(r -> r.kind().equals("PSP_AVAILABLE")).count());
    assertEquals(
        0L,
        transactions.read(
            tenantA,
            () ->
                runtime.queryForObject(
                    "SELECT count(*) FROM ledger_account_balances", Long.class)));
    assertEquals(
        0L,
        transactions.read(
            tenantA,
            () -> runtime.queryForObject("SELECT count(*) FROM ledger_entries", Long.class)));
    assertEquals(
        ownA.stream().map(r -> r.amount()).toList(),
        ExecutionContexts.call(tenantA, accounts::balances).stream().map(r -> r.amount()).toList());
  }

  @Test
  void postedRecordsAndSourceAmountsCannotBeMutatedOrAppendedLater() {
    var journal = ExecutionContexts.call(executor, () -> postings.capture(captureA));
    sqlState(
        "42501",
        () ->
            transactions.write(
                executor,
                () ->
                    runtime.update(
                        "UPDATE ledger_entries SET amount=amount+1 WHERE journal_id=?", journal)));
    sqlState(
        "23514",
        () ->
            ownerJdbc()
                .update("UPDATE ledger_entries SET amount=amount+1 WHERE journal_id=?", journal));
    sqlState("23514", () -> ownerJdbc().update("DELETE FROM ledger_journals WHERE id=?", journal));
    sqlState(
        "23514", () -> ownerJdbc().update("UPDATE payments SET amount=101 WHERE id=?", paymentA));
    sqlState(
        "23514",
        () ->
            ownerJdbc()
                .update(
                    "INSERT INTO ledger_entries SELECT journal_id,99,platform_entity_id,environment,currency,book_id,account_id,organization_id,side,amount FROM ledger_entries WHERE journal_id=? AND line_no=1",
                    journal));
    assertEquals(2L, count("ledger_entries"));
  }

  @Test
  void confirmedFundingStillPostsAfterSalesOrOrganizationAreSuspended() {
    ExecutionContexts.call(executor, () -> postings.capture(captureA));
    ownerJdbc()
        .update(
            "UPDATE provider_accounts SET status='DISABLED',sales_enabled=false WHERE id=?", root);
    ownerJdbc()
        .update("UPDATE organizations SET status='SUSPENDED',version=version+1 WHERE id=?", a);
    assertNotNull(
        ExecutionContexts.call(executor, () -> postings.funding(fundingA, usd("3"), usd("1"))));
    assertEquals(2L, count("ledger_journals"));
  }

  @Test
  void concurrentConnectionsCommitOnlyOnePermanentBusinessEffect() throws Exception {
    var dataSource =
        new RlsDataSource(new DriverManagerDataSource(database, "app_user", runtimePassword));
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(4)) {
      var futures = new ArrayList<java.util.concurrent.Future<UUID>>();
      for (int i = 0; i < 8; i++)
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return ExecutionContexts.callChecked(
                      executor,
                      () -> {
                        try (var c = dataSource.getConnection()) {
                          c.setAutoCommit(false);
                          try (var statement =
                              c.prepareStatement("SELECT ledger_post_capture(?)")) {
                            statement.setObject(1, captureA);
                            try (var rows = statement.executeQuery()) {
                              assertTrue(rows.next());
                              var id = rows.getObject(1, UUID.class);
                              c.commit();
                              return id;
                            }
                          }
                        }
                      });
                }));
      start.countDown();
      UUID expected = null;
      for (var future : futures) {
        var id = future.get(20, TimeUnit.SECONDS);
        if (expected == null) expected = id;
        else assertEquals(expected, id);
      }
    }
    assertEquals(1L, count("ledger_journals"));
    assertEquals(2L, count("ledger_entries"));
  }

  private void assertPlan(UUID journal, PostingPlan plan) {
    var actual =
        ownerJdbc()
            .query(
                "SELECT a.account_kind,e.side,e.amount,a.organization_id FROM ledger_entries e JOIN ledger_accounts a ON a.id=e.account_id WHERE e.journal_id=? ORDER BY e.line_no",
                (r, n) ->
                    r.getString(1)
                        + "|"
                        + r.getString(2)
                        + "|"
                        + r.getBigDecimal(3).stripTrailingZeros().toPlainString()
                        + "|"
                        + r.getObject(4),
                journal);
    var expected =
        plan.lines().stream()
            .map(
                line ->
                    line.account()
                        + "|"
                        + line.side()
                        + "|"
                        + line.value().amount().stripTrailingZeros().toPlainString()
                        + "|"
                        + line.organizationId())
            .toList();
    assertEquals(expected, actual);
  }

  private void rawJournal(Connection c, UUID journal) throws SQLException {
    sql(
        c,
        "INSERT INTO ledger_journals(id,platform_entity_id,environment,currency,book_id,organization_id,payment_id,merchant_provider_account_id,provider_account_id,effect,business_reference,fingerprint,evidence_event_id,gross,provider_fee,platform_fee,actor_id,service_grant_id,correlation_id) VALUES(?,?,'SANDBOX','USD',?,?,?,?,?,?,?,repeat('0',64),?,?,0,0,?,?,'raw-fixture')",
        journal,
        entity,
        book,
        a,
        paymentA,
        bindingA,
        root,
        "CAPTURE",
        "fixture:" + journal,
        captureA,
        new BigDecimal("100"),
        service,
        grant);
  }

  private long count(String table) {
    if (!Set.of("ledger_journals", "ledger_entries", "ledger_accounts").contains(table))
      throw new IllegalArgumentException();
    return ownerJdbc()
        .queryForObject(
            "SELECT count(*) FROM " + table + " WHERE platform_entity_id=?", Long.class, entity);
  }

  private UUID evidence(UUID org, UUID payment, String effect, int version) throws Exception {
    var id = UUID.randomUUID();
    try (var c = owner()) {
      sql(
          c,
          "INSERT INTO outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload) VALUES(?,'ORGANIZATION',?,?,'SANDBOX',?,1,'PAYMENT',?,?,'SERVICE',?,'journal-fixture','{}')",
          id,
          org,
          org,
          "PAYMENT_" + effect + "_CONFIRMED",
          payment,
          version,
          service);
    }
    return id;
  }

  private ExecutionContext serviceContext(
      UUID platform, UUID serviceGrant, Environment environment) {
    return new ExecutionContext(
        Scope.PLATFORM,
        Actor.SERVICE,
        service,
        null,
        0,
        null,
        platform,
        environment,
        Set.of("platform:ledger:post"),
        0,
        "journal-test",
        null,
        serviceGrant,
        null,
        null,
        null);
  }

  private static ExecutionContext tenant(UUID user, UUID org) {
    return new ExecutionContext(
        Scope.ORGANIZATION,
        Actor.USER,
        user,
        user + "@journal.example",
        0,
        org,
        null,
        Environment.SANDBOX,
        OrganizationRole.OWNER.permissions(Environment.SANDBOX),
        0,
        "journal-tenant",
        null,
        null,
        null,
        null,
        Instant.now());
  }

  private static Money usd(String value) {
    return Money.parse(value, "USD");
  }

  private static String balance(List<JournalRepository.Balance> rows, String kind) {
    return rows.stream().filter(r -> r.kind().equals(kind)).findFirst().orElseThrow().amount();
  }

  private static void amount(String expected, String actual) {
    assertEquals(0, new BigDecimal(expected).compareTo(new BigDecimal(actual)));
  }

  private JdbcTemplate ownerJdbc() {
    return new JdbcTemplate(new DriverManagerDataSource(database, ownerUser, ownerPassword));
  }

  private Connection owner() throws SQLException {
    return DriverManager.getConnection(database, ownerUser, ownerPassword);
  }

  private static void sql(Connection c, String sql, Object... arguments) throws SQLException {
    try (var statement = c.prepareStatement(sql)) {
      for (int i = 0; i < arguments.length; i++) statement.setObject(i + 1, arguments[i]);
      statement.executeUpdate();
    }
  }

  private static void sqlState(String expected, org.junit.jupiter.api.function.Executable action) {
    var error = assertThrows(DataAccessException.class, action);
    assertTrue(error.getMostSpecificCause() instanceof SQLException, error.toString());
    assertEquals(expected, ((SQLException) error.getMostSpecificCause()).getSQLState());
  }
}
