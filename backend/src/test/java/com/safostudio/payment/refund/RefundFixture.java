package com.safostudio.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.ledger.posting.repository.LedgerContractRepository;
import com.safostudio.payment.ledger.posting.service.JournalPostingService;
import com.safostudio.payment.ledger.posting.service.LedgerContractService;
import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.payment.domain.PaymentCommand;
import com.safostudio.payment.payment.repository.PaymentExecutionRepository;
import com.safostudio.payment.payment.service.PaymentCommands;
import com.safostudio.payment.provider.service.ProviderExecution;
import com.safostudio.payment.refund.domain.RefundCapacity;
import com.safostudio.payment.refund.domain.RefundRequestCommand;
import com.safostudio.payment.refund.repository.RefundRepository;
import com.safostudio.payment.refund.service.RefundCommands;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Actor;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContext.Scope;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.worker.repository.WorkerClaims;
import com.safostudio.payment.worker.service.ExecutionRunner;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;

/**
 * Real runtime-role SQL for request/quota and ledger contracts, not a provider refund simulator.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "spring.config.location=classpath:application-access-test.yaml")
@ActiveProfiles("access-test")
abstract class RefundFixture {
  @Value("${spring.flyway.url}")
  String database;

  @Value("${spring.flyway.user}")
  String ownerUser;

  @Value("${spring.flyway.password}")
  String ownerPassword;

  @Value("${spring.datasource.password}")
  String runtimePassword;

  @Autowired RefundCommands refunds;
  @Autowired RefundRepository repository;
  @Autowired PaymentCommands payments;
  @Autowired PaymentExecutionRepository executions;
  @Autowired ProviderExecution provider;
  @Autowired ExecutionTransactions tx;
  @Autowired JdbcTemplate runtime;
  @Autowired JournalPostingService postings;
  @Autowired LedgerContractService contracts;
  @Autowired LedgerContractRepository ledger;
  UUID org, otherOrg, alice, bob, entity, root, book, binding, service, grant, payment;
  ExecutionContext tenant, finance, executor;

  @BeforeEach
  void fixture() throws Exception {
    assertTrue(database.endsWith("/payment_test"));
    org = UUID.randomUUID();
    otherOrg = UUID.randomUUID();
    alice = UUID.randomUUID();
    bob = UUID.randomUUID();
    entity = UUID.randomUUID();
    root = UUID.randomUUID();
    book = UUID.randomUUID();
    binding = UUID.randomUUID();
    service = UUID.randomUUID();
    grant = UUID.randomUUID();
    try (var c = owner()) {
      c.setAutoCommit(false);
      sql(c, "INSERT INTO platform_entities VALUES(?,'Refund request fixture',now())", entity);
      for (var user : List.of(alice, bob))
        sql(
            c,
            "INSERT INTO users(id,email,first_name,last_name,status,email_verified_at) VALUES(?,?,'Refund','Fixture','ACTIVE',now())",
            user,
            user + "@refund.example");
      sql(
          c,
          "INSERT INTO organizations(id,name,created_by) VALUES(?,'Refund A',?),(?,'Refund B',?)",
          org,
          alice,
          otherOrg,
          alice);
      sql(
          c,
          "INSERT INTO organization_memberships(id,organization_id,user_id,role) VALUES(?,?,?,'OWNER'),(?,?,?,'FINANCE'),(?,?,?,'OWNER')",
          UUID.randomUUID(),
          org,
          alice,
          UUID.randomUUID(),
          org,
          bob,
          UUID.randomUUID(),
          otherOrg,
          alice);
      sql(c, "INSERT INTO platform_user_roles(user_id,role) VALUES(?,'PLATFORM_FINANCE')", bob);
      sql(
          c,
          "INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region,status,sales_enabled,refunds_enabled) VALUES(?,?,'SANDBOX','10000000-0000-0000-0000-000000000002',true,'TEST','ACTIVE',true,true)",
          root,
          entity);
      sql(
          c,
          "INSERT INTO books(id,platform_entity_id,environment,currency) VALUES(?,?,'SANDBOX','USD')",
          book,
          entity);
      sql(
          c,
          "INSERT INTO merchant_provider_accounts(id,organization_id,environment,platform_entity_id,provider_account_id,verification_status,sales_enabled,refunds_enabled) VALUES(?,?,'SANDBOX',?,?,'VERIFIED',true,true)",
          binding,
          org,
          entity,
          root);
      sql(
          c,
          "INSERT INTO provider_account_capabilities VALUES(?,'SANDBOX',?,'CARD','USD',true,true,true,0.01,1000000)",
          entity,
          root);
      sql(
          c,
          "INSERT INTO merchant_provider_capabilities VALUES(?,'SANDBOX',?,'CARD','USD',true,true,true)",
          org,
          binding);
      sql(
          c,
          "INSERT INTO service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at) VALUES(?,'PLATFORM',?,?,'SANDBOX',?,ARRAY['platform:payment:execute','platform:refund:execute','platform:task:execute','platform:ledger:post','platform:provider_secret:execute'],now()+interval '1 hour')",
          grant,
          entity,
          entity,
          service);
      sql(
          c,
          "INSERT INTO worker_assignments(login_role,service_id) VALUES('app_worker',?)",
          service);
      var pricing = UUID.randomUUID();
      sql(
          c,
          "INSERT INTO pricing_policies(id,platform_entity_id,environment,code) VALUES(?,?,'SANDBOX','REFUND_ZERO')",
          pricing,
          entity);
      sql(
          c,
          "INSERT INTO fee_agreements(id,organization_id,environment,platform_entity_id,pricing_policy_id,currency,fixed_amount,percentage) VALUES(?,?,'SANDBOX',?,?,'USD',0,0)",
          UUID.randomUUID(),
          org,
          entity,
          pricing);
      c.commit();
    }
    tenant = tenant(alice, org, OrganizationRole.OWNER, Environment.SANDBOX);
    finance =
        new ExecutionContext(
            Scope.PLATFORM,
            Actor.USER,
            bob,
            bob + "@refund.example",
            0,
            null,
            entity,
            Environment.SANDBOX,
            Set.of("platform:ledger:approve", "platform:treasury:read"),
            0,
            "refund-finance",
            null,
            null,
            null,
            null,
            Instant.now());
    payment = newPayment("original");
    var queue =
        new WorkerClaims(new DriverManagerDataSource(database, "app_worker", runtimePassword));
    var first = queue.claim(service, "SAGA", 60).orElseThrow();
    executor = first.execution();
    var runner = new ExecutionRunner(executions, tx, provider);
    runner.run(first);
    runner.run(queue.claim(service, "SAGA", 60).orElseThrow());
    var event = event(payment, "PAYMENT_FUNDING_CONFIRMED", "PAYMENT", 100);
    ExecutionContexts.call(executor, () -> postings.funding(event, usd("0")));
  }

  @AfterEach
  void noLeakedContext() {
    assertNull(ExecutionContexts.current());
  }

  protected UUID request(String key, String amount) {
    return ExecutionContexts.call(tenant, () -> refunds.request(command(key, amount)));
  }

  protected RefundRequestCommand command(String key, String amount) {
    return new RefundRequestCommand(payment, usd(amount), key, "Возврат ∣ " + key);
  }

  protected RefundCapacity capacity() {
    return ExecutionContexts.call(tenant, () -> refunds.capacity(payment).orElseThrow());
  }

  protected List<RefundRepository.Refund> rows() {
    return ExecutionContexts.call(tenant, () -> refunds.forPayment(payment, null, 50).items());
  }

  protected void amounts(String refunded, String reserved, String available) {
    var c = capacity();
    assertEquals(usd(refunded), c.refunded());
    assertEquals(usd(reserved), c.reserved());
    assertEquals(usd(available), c.refundable());
  }

  protected UUID prepare(UUID id) {
    return ExecutionContexts.call(executor, () -> contracts.prepare(evidence(id)));
  }

  protected UUID approve(UUID id) {
    var a = prepare(id);
    var hash = tx.read(executor, () -> ledger.approval(a).payloadHash());
    ExecutionContexts.call(finance, () -> contracts.approve(a, hash));
    return a;
  }

  protected UUID evidence(UUID id) {
    return ownerJdbc()
        .queryForObject(
            "SELECT reservation_request_event_id FROM refund_requests WHERE id=?", UUID.class, id);
  }

  protected UUID result(UUID approval, String status, long version) {
    return event(approval, "RESERVATION_" + status, "LEDGER_RESERVATION", version);
  }

  protected UUID event(UUID aggregate, String type, String aggregateType, long version) {
    var id = UUID.randomUUID();
    ownerJdbc()
        .update(
            "INSERT INTO outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload) VALUES(?,'ORGANIZATION',?,?,'SANDBOX',?,1,?,?,?,'SERVICE',?,'refund-fixture','{}')",
            id,
            org,
            org,
            type,
            aggregateType,
            aggregate,
            version,
            service);
    return id;
  }

  protected UUID newPayment(String key) {
    return ExecutionContexts.call(
        tenant,
        () ->
            payments.create(
                new PaymentCommand(
                    binding,
                    usd("100"),
                    "CARD",
                    key,
                    key,
                    Instant.now().plus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS),
                    5000),
                grant));
  }

  protected ExecutionContext tenant(
      UUID user, UUID organization, OrganizationRole role, Environment env) {
    return new ExecutionContext(
        Scope.ORGANIZATION,
        Actor.USER,
        user,
        user + "@refund.example",
        0,
        organization,
        null,
        env,
        role.permissions(env),
        0,
        "refund-" + org,
        null,
        null,
        null,
        null,
        Instant.now());
  }

  protected Money usd(String amount) {
    return Money.parse(amount, "USD");
  }

  protected JdbcTemplate ownerJdbc() {
    return new JdbcTemplate(new DriverManagerDataSource(database, ownerUser, ownerPassword));
  }

  protected Connection owner() throws SQLException {
    return DriverManager.getConnection(database, ownerUser, ownerPassword);
  }

  protected static void sql(Connection c, String query, Object... args) throws SQLException {
    try (var statement = c.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      statement.executeUpdate();
    }
  }
}
