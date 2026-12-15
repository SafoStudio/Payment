package com.safostudio.payment.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.provider.crypto.CryptoService.CryptoOperationException;
import com.safostudio.payment.provider.domain.ProviderCapability;
import com.safostudio.payment.provider.repository.ProviderLifecycleRepository.BindingReview;
import com.safostudio.payment.provider.repository.ProviderSecretRepository;
import com.safostudio.payment.provider.service.ProviderSecrets;
import com.safostudio.payment.provider.service.ProviderService;
import com.safostudio.payment.routing.service.RoutingService;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Actor;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContext.Scope;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.user.domain.PlatformRole;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "spring.config.location=classpath:application-access-test.yaml")
@ActiveProfiles("access-test")
class ProviderLifecycleIT {
  private static final UUID entity = UUID.randomUUID();

  @DynamicPropertySource
  static void isolatedOperator(DynamicPropertyRegistry properties) {
    properties.add("payment.platform.entity-id", entity::toString);
  }

  private static final UUID PROVIDER = UUID.fromString("10000000-0000-0000-0000-000000000002");

  @Value("${spring.flyway.url}")
  String database;

  @Value("${spring.flyway.user}")
  String ownerUser;

  @Value("${spring.flyway.password}")
  String ownerPassword;

  @Autowired ProviderService providers;
  @Autowired ProviderSecrets secrets;
  @Autowired ProviderSecretRepository secretRepository;
  @Autowired RoutingService routing;
  @Autowired ExecutionTransactions tx;
  @Autowired JdbcTemplate jdbc;
  private UUID alice, bob, operator, risk, a, b, root, bindingA, bindingB;
  private ExecutionContext ca, cb, admin, reviewer;

  @Test
  void routingAndBindingSelectionRejectInvalidCurrencyPrecisionBeforeEligibility() {
    for (var amount : new String[] {"0", "1.001", "1000000000000000"}) {
      assertThrows(
          BusinessException.class,
          () -> call(ca, () -> routing.preview("CARD", "USD", new BigDecimal(amount))));
      assertThrows(
          BusinessException.class,
          () ->
              call(
                  ca,
                  () ->
                      providers.findEligible(
                          bindingA, "SALE", "CARD", "USD", new BigDecimal(amount))));
    }
  }

  @BeforeEach
  void fixture() throws Exception {
    assertTrue(database.endsWith("/payment_test"));
    alice = UUID.randomUUID();
    bob = UUID.randomUUID();
    operator = UUID.randomUUID();
    risk = UUID.randomUUID();
    a = UUID.randomUUID();
    b = UUID.randomUUID();
    try (var c = owner()) {
      c.setAutoCommit(false);
      sql(
          c,
          "INSERT INTO platform_entities(id,name) VALUES(?,'Isolated provider lifecycle fixture') ON CONFLICT(id) DO NOTHING",
          entity);
      for (UUID user : List.of(alice, bob, operator, risk))
        sql(
            c,
            "INSERT INTO users(id,email,first_name,last_name,status,email_verified_at) VALUES(?,?,'Provider','Fixture','ACTIVE',now())",
            user,
            user + "@provider.example");
      sql(
          c,
          "INSERT INTO platform_user_roles(user_id,role) VALUES(?,'PLATFORM_ADMIN'),(?,'PLATFORM_RISK')",
          operator,
          risk);
      sql(
          c,
          "INSERT INTO organizations(id,name,created_by) VALUES(?,'Provider A',?),(?,'Provider B',?)",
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
      c.commit();
    }
    ca = context(alice, a, null, OrganizationRole.OWNER.permissions(Environment.SANDBOX));
    cb = context(bob, b, null, OrganizationRole.OWNER.permissions(Environment.SANDBOX));
    admin = context(operator, null, entity, PlatformRole.PLATFORM_ADMIN.permissions());
    reviewer = context(risk, null, entity, PlatformRole.PLATFORM_RISK.permissions());
    root = call(admin, () -> providers.createAccount(PROVIDER, "LOCAL"));
    call(admin, () -> providers.updateAccount(root, 0, "ACTIVE", true, true, true));
    call(admin, () -> providers.capability(root, 1, capability(true, true, true)));
    UUID requestA = call(ca, () -> providers.request(PROVIDER));
    UUID requestB = call(cb, () -> providers.request(PROVIDER));
    bindingA = call(reviewer, () -> providers.bind(requestA, root));
    bindingB = call(reviewer, () -> providers.bind(requestB, root));
    verify(bindingA);
    verify(bindingB);
  }

  @Test
  void sharedRootUsesSeparateBindingsAndTenantCannotProvisionOrReadSecrets() {
    assertNotEquals(bindingA, bindingB);
    assertEquals(
        List.of(bindingA), call(ca, providers::connections).stream().map(c -> c.id()).toList());
    assertEquals(
        root,
        call(ca, () -> providers.eligible(bindingA, "SALE", "CARD", "USD", BigDecimal.TEN))
            .providerAccountId());
    assertEquals(
        root,
        call(cb, () -> providers.eligible(bindingB, "SALE", "CARD", "USD", BigDecimal.TEN))
            .providerAccountId());
    assertTrue(
        call(ca, () -> providers.bindingCapabilities(bindingA, false)).getFirst().salesEnabled());
    assertTrue(call(ca, () -> providers.bindingCapabilities(bindingB, false)).isEmpty());
    assertThrows(
        BusinessException.class,
        () -> call(ca, () -> providers.eligible(bindingB, "SALE", "CARD", "USD", BigDecimal.TEN)));
    assertThrows(AccessDeniedException.class, () -> call(ca, providers::accounts));
    assertThrows(
        AccessDeniedException.class, () -> call(ca, () -> providers.bind(UUID.randomUUID(), root)));
    assertThrows(
        AccessDeniedException.class,
        () ->
            call(
                admin,
                () ->
                    providers.review(
                        bindingA,
                        2,
                        new BindingReview("VERIFIED", "merchant", null, null, true, true, true))));
    assertThrows(
        AccessDeniedException.class,
        () ->
            call(
                ca,
                () ->
                    secrets.rotate(
                        new ProviderSecrets.RotateInput(root, "api_key", "never exposed", -1))));
    assertThrows(AccessDeniedException.class, () -> call(reviewer, () -> secrets.metadata(root)));
    assertThrows(
        DataAccessException.class,
        () -> tx.read(admin, () -> jdbc.queryForList("SELECT * FROM provider_credentials")));
  }

  @Test
  void routingIsDeterministicScopedAndRechecksVerificationCapabilitiesAndLimits() {
    UUID first = call(ca, () -> routing.create(bindingA, "CARD", "USD", 10));
    assertThrows(
        BusinessException.class, () -> call(ca, () -> routing.create(bindingA, "CARD", "USD", 20)));
    var draft = call(ca, () -> routing.list("CARD", "USD")).getFirst();
    assertEquals(first, draft.id());
    assertEquals(10, draft.priority());
    assertFalse(draft.enabled());
    call(ca, () -> routing.update(first, 0, 10, true));
    assertEquals(
        bindingA, call(ca, () -> routing.preview("CARD", "USD", BigDecimal.TEN)).bindingId());
    assertThrows(
        BusinessException.class,
        () -> call(cb, () -> routing.preview("CARD", "USD", BigDecimal.TEN)));
    assertThrows(
        BusinessException.class, () -> call(ca, () -> routing.create(bindingB, "CARD", "USD", 1)));
    assertThrows(BusinessException.class, () -> call(ca, () -> routing.update(first, 0, 0, true)));
    assertThrows(
        BusinessException.class,
        () -> call(ca, () -> routing.preview("CARD", "EUR", BigDecimal.TEN)));
    assertThrows(
        BusinessException.class,
        () -> call(ca, () -> routing.preview("CARD", "USD", new BigDecimal("1001"))));
    call(
        reviewer,
        () ->
            providers.review(
                bindingA,
                2,
                new BindingReview(
                    "PENDING", "merchant-" + bindingA, null, null, false, true, true)));
    assertThrows(
        BusinessException.class,
        () -> call(ca, () -> routing.preview("CARD", "USD", BigDecimal.TEN)));
    assertEquals(
        bindingA,
        call(ca, () -> providers.eligible(bindingA, "REFUND", "CARD", "USD", BigDecimal.ONE))
            .bindingId());
    assertEquals(
        bindingA,
        call(ca, () -> providers.eligible(bindingA, "STATUS", "CARD", "USD", null)).bindingId());
    call(
        reviewer,
        () -> providers.bindingCapability(bindingA, 3, "CARD", "USD", false, false, false));
    assertThrows(
        BusinessException.class,
        () ->
            call(ca, () -> providers.eligible(bindingA, "REFUND", "CARD", "USD", BigDecimal.ONE)));
    assertThrows(
        BusinessException.class,
        () -> call(ca, () -> providers.eligible(bindingA, "STATUS", "CARD", "USD", null)));
  }

  @Test
  void routingSkipsAnIneligiblePreferredOwnBindingAndUsesItsExplicitPriorityOnceVerified() {
    UUID first = call(ca, () -> routing.create(bindingA, "CARD", "USD", 10));
    call(ca, () -> routing.update(first, 0, 10, true));
    UUID request = call(ca, () -> providers.request(PROVIDER));
    UUID preferred = call(reviewer, () -> providers.bind(request, root));
    UUID rule = call(ca, () -> routing.create(preferred, "CARD", "USD", 1));
    call(ca, () -> routing.update(rule, 0, 1, true));
    assertEquals(
        bindingA, call(ca, () -> routing.preview("CARD", "USD", BigDecimal.TEN)).bindingId());
    verify(preferred);
    assertEquals(
        preferred, call(ca, () -> routing.preview("CARD", "USD", BigDecimal.TEN)).bindingId());
    var preview = call(ca, () -> routing.preview("CARD", "USD", BigDecimal.TEN));
    assertEquals(preferred, preview.bindingId());
    assertEquals(rule, preview.ruleId());
    assertEquals(1, preview.priority());
    assertEquals("1", preview.ruleVersion());
    call(ca, () -> routing.update(rule, 1, 1, false));
    assertEquals(
        bindingA, call(ca, () -> routing.preview("CARD", "USD", BigDecimal.TEN)).bindingId());
    assertEquals(
        0,
        tx.read(
            ca,
            () ->
                jdbc.queryForObject(
                    "SELECT count(*) FROM provider_account_capabilities", Integer.class)));
    assertEquals(
        0,
        tx.read(
            ca,
            () ->
                jdbc.queryForObject(
                    "SELECT count(*) FROM merchant_provider_capabilities WHERE merchant_provider_account_id=?",
                    Integer.class,
                    bindingB)));
  }

  @Test
  void routingBreaksEqualPrioritiesByRuleId() {
    UUID request = call(ca, () -> providers.request(PROVIDER));
    UUID secondBinding = call(reviewer, () -> providers.bind(request, root));
    verify(secondBinding);
    UUID first = call(ca, () -> routing.create(bindingA, "CARD", "USD", 10));
    UUID second = call(ca, () -> routing.create(secondBinding, "CARD", "USD", 10));
    call(ca, () -> routing.update(first, 0, 10, true));
    call(ca, () -> routing.update(second, 0, 10, true));

    UUID expected = first.toString().compareTo(second.toString()) < 0 ? first : second;
    var decision = call(ca, () -> routing.preview("CARD", "USD", BigDecimal.TEN));
    assertEquals(expected, decision.ruleId());
    assertEquals(expected.equals(first) ? bindingA : secondBinding, decision.bindingId());
  }

  @Test
  void disablingNewSalesPreservesOriginalRefundAndStatusDespiteRouteRemoval() {
    UUID rule = call(ca, () -> routing.create(bindingA, "CARD", "USD", 1));
    call(ca, () -> routing.update(rule, 0, 1, true));
    call(admin, () -> providers.updateAccount(root, 2, "DISABLED", false, true, true));
    var effective = call(ca, () -> providers.bindingCapabilities(bindingA, false)).getFirst();
    assertFalse(effective.salesEnabled());
    assertTrue(effective.refundsEnabled());
    assertTrue(effective.statusEnabled());
    assertThrows(
        BusinessException.class,
        () -> call(ca, () -> routing.preview("CARD", "USD", BigDecimal.TEN)));
    call(ca, () -> routing.delete(rule, 1));
    assertEquals(
        root,
        call(ca, () -> providers.eligible(bindingA, "REFUND", "CARD", "USD", BigDecimal.ONE))
            .providerAccountId());
    assertEquals(
        root,
        call(ca, () -> providers.eligible(bindingA, "STATUS", "CARD", "USD", null))
            .providerAccountId());
    call(admin, () -> providers.capability(root, 3, capability(false, false, false)));
    assertThrows(
        BusinessException.class,
        () ->
            call(ca, () -> providers.eligible(bindingA, "REFUND", "CARD", "USD", BigDecimal.ONE)));
    assertThrows(
        BusinessException.class,
        () -> call(ca, () -> providers.eligible(bindingA, "STATUS", "CARD", "USD", null)));
  }

  @Test
  void secretRotationCasReencryptionRevocationAndAuditDoNotExposePlaintext() throws Exception {
    String value = "psp-master-test-value-" + UUID.randomUUID();
    assertTrue(
        call(
            admin,
            () -> secrets.rotate(new ProviderSecrets.RotateInput(root, "api_key", value, -1))));
    assertEquals(0, call(admin, () -> secrets.metadata(root)).getFirst().version());
    assertThrows(
        BusinessException.class,
        () ->
            call(
                admin,
                () ->
                    secrets.rotate(new ProviderSecrets.RotateInput(root, "api_key", "stale", -1))));
    String previous =
        tx.read(admin, () -> secretRepository.ciphertexts(root, false).getFirst().ciphertext());
    assertFalse(previous.contains(value));
    assertEquals(1, call(admin, () -> secrets.reencrypt(root)));
    String next =
        tx.read(admin, () -> secretRepository.ciphertexts(root, false).getFirst().ciphertext());
    assertNotEquals(previous, next);
    assertThrows(
        BusinessException.class, () -> call(admin, () -> secrets.revoke(root, "api_key", 0)));
    assertTrue(call(admin, () -> secrets.revoke(root, "api_key", 1)));
    assertTrue(call(admin, () -> secrets.metadata(root)).getFirst().revoked());
    assertTrue(tx.read(admin, () -> secretRepository.ciphertexts(root, false)).isEmpty());
    assertTrue(tx.read(admin, () -> secretRepository.ciphertexts(root, true)).isEmpty());
    try (var c = owner();
        var s =
            c.prepareStatement(
                "SELECT action,result FROM audit_log WHERE subject_id=? ORDER BY created_at,id")) {
      s.setObject(1, root);
      try (var rows = s.executeQuery()) {
        int rotations = 0;
        while (rows.next()) {
          assertFalse(rows.getString(2).contains(value));
          if (rows.getString(1).equals("PROVIDER_SECRET_ROTATED")) rotations++;
        }
        assertEquals(2, rotations);
      }
    }
  }

  @Test
  void accountReencryptionRollsBackEveryRevisionWhenOneCiphertextCannotBeAuthenticated()
      throws Exception {
    call(
        admin,
        () -> secrets.rotate(new ProviderSecrets.RotateInput(root, "api_key", "first-secret", -1)));
    call(
        admin,
        () ->
            secrets.rotate(
                new ProviderSecrets.RotateInput(root, "webhook_secret", "second-secret", -1)));
    try (var c = owner()) {
      sql(
          c,
          "UPDATE provider_credentials SET ciphertext='corrupt' WHERE provider_account_id=? AND credential_key='webhook_secret'",
          root);
    }
    assertThrows(CryptoOperationException.class, () -> call(admin, () -> secrets.reencrypt(root)));
    assertEquals(
        List.of(0L, 0L),
        call(admin, () -> secrets.metadata(root)).stream().map(m -> m.version()).toList());
  }

  @Test
  void stalePlatformRoleAndMembershipAreRejectedBeforeConfigurationWrites() throws Exception {
    try (var c = owner()) {
      sql(c, "DELETE FROM platform_user_roles WHERE user_id=?", operator);
      sql(c, "UPDATE organization_memberships SET version=version+1 WHERE organization_id=?", a);
    }
    assertThrows(
        AccessDeniedException.class,
        () ->
            call(
                admin,
                () ->
                    secrets.rotate(
                        new ProviderSecrets.RotateInput(root, "api_key", "denied", -1))));
    assertThrows(AccessDeniedException.class, () -> call(ca, providers::connections));
  }

  @Test
  void onlyExplicitPlatformServiceGrantCanExtractExecutionCiphertextsAndRevocationIsImmediate()
      throws Exception {
    call(
        admin,
        () ->
            secrets.rotate(
                new ProviderSecrets.RotateInput(root, "api_key", "service-only-secret", -1)));
    UUID service = UUID.randomUUID();
    UUID grant = UUID.randomUUID();
    try (var c = owner()) {
      sql(
          c,
          "INSERT INTO service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at) VALUES(?,'PLATFORM',?,?,'SANDBOX',?,ARRAY['platform:provider_secret:execute'],now()+interval '1 hour')",
          grant,
          entity,
          entity,
          service);
    }
    var execution =
        new ExecutionContext(
            Scope.PLATFORM,
            Actor.SERVICE,
            service,
            null,
            0,
            null,
            entity,
            Environment.SANDBOX,
            Set.of("platform:provider_secret:execute"),
            0,
            "secret-use",
            null,
            grant,
            null,
            null,
            null);
    assertEquals(1, tx.read(execution, () -> secretRepository.ciphertexts(root, true)).size());
    assertTrue(tx.read(admin, () -> secretRepository.ciphertexts(root, true)).isEmpty());
    assertTrue(
        tx.read(
                ca,
                () -> jdbc.queryForList("SELECT * FROM provider_secret_ciphertexts(?,true)", root))
            .isEmpty());
    assertThrows(
        DataAccessException.class,
        () -> tx.read(execution, () -> jdbc.queryForList("SELECT * FROM provider_credentials")));
    try (var c = owner()) {
      sql(c, "UPDATE service_grants SET revoked_at=now() WHERE id=?", grant);
    }
    assertTrue(tx.read(execution, () -> secretRepository.ciphertexts(root, true)).isEmpty());
  }

  @Test
  void accountAndBindingCapabilityChangesRequireCurrentParentVersionAndRollbackOnFailure() {
    assertThrows(
        BusinessException.class,
        () -> call(admin, () -> providers.capability(root, 1, capability(false, false, false))));
    assertTrue(
        call(ca, () -> providers.eligible(bindingA, "SALE", "CARD", "USD", BigDecimal.TEN))
            != null);
    assertThrows(
        BusinessException.class,
        () ->
            call(
                reviewer,
                () ->
                    providers.bindingCapability(bindingA, 1, "CARD", "USD", false, false, false)));
    assertEquals(
        2,
        call(reviewer, providers::platformBindings).stream()
            .filter(b -> b.id().equals(bindingA))
            .findFirst()
            .orElseThrow()
            .version());
    assertEquals(
        2,
        call(admin, providers::accounts).stream()
            .filter(a -> a.id().equals(root))
            .findFirst()
            .orElseThrow()
            .version());
  }

  @Test
  void wrongEntityEnvironmentAndMockLiveFailClosed() {
    var wrong =
        context(operator, null, UUID.randomUUID(), PlatformRole.PLATFORM_ADMIN.permissions());
    assertTrue(call(wrong, providers::accounts).isEmpty());
    assertThrows(
        BusinessException.class,
        () -> call(wrong, () -> providers.updateAccount(root, 2, "ACTIVE", true, true, true)));
    var live =
        new ExecutionContext(
            Scope.PLATFORM,
            Actor.USER,
            operator,
            operator + "@provider.example",
            0,
            null,
            entity,
            Environment.LIVE,
            PlatformRole.PLATFORM_ADMIN.permissions(),
            0,
            "provider-live",
            null,
            null,
            null,
            null,
            Instant.now());
    assertThrows(
        BusinessException.class,
        () -> call(live, () -> providers.createAccount(PROVIDER, "LOCAL")));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                live,
                () ->
                    secretRepository.write(
                        root,
                        "api_key",
                        "ciphertext that must never be accepted across environments",
                        1,
                        -1,
                        false)));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                admin,
                () -> {
                  jdbc.update(
                      "UPDATE merchant_provider_accounts SET provider_account_id=? WHERE id=?",
                      UUID.randomUUID(),
                      bindingA);
                  return null;
                }));
  }

  private void verify(UUID binding) {
    call(
        reviewer,
        () ->
            providers.review(
                binding,
                0,
                new BindingReview(
                    "VERIFIED", "merchant-" + binding, null, null, true, true, true)));
    call(reviewer, () -> providers.bindingCapability(binding, 1, "CARD", "USD", true, true, true));
  }

  private static ProviderCapability capability(boolean sales, boolean refunds, boolean status) {
    return new ProviderCapability(
        "CARD", "USD", sales, refunds, status, new BigDecimal("0.01"), new BigDecimal("1000.00"));
  }

  private static ExecutionContext context(
      UUID actor, UUID org, UUID entity, Set<String> permissions) {
    return new ExecutionContext(
        org == null ? Scope.PLATFORM : Scope.ORGANIZATION,
        Actor.USER,
        actor,
        actor + "@provider.example",
        0,
        org,
        entity,
        Environment.SANDBOX,
        permissions,
        0,
        "provider-" + UUID.randomUUID(),
        null,
        null,
        null,
        null,
        Instant.now());
  }

  private static <T> T call(ExecutionContext context, Supplier<T> action) {
    return ExecutionContexts.call(context, action);
  }

  private Connection owner() throws Exception {
    return DriverManager.getConnection(database, ownerUser, ownerPassword);
  }

  private static void sql(Connection c, String query, Object... args) throws Exception {
    try (var s = c.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
      s.executeUpdate();
    }
  }
}
