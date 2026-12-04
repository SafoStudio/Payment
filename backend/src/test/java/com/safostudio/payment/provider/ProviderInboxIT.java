package com.safostudio.payment.provider;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.provider.adapter.ProviderRequest.Operation;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.crypto.CryptoService;
import com.safostudio.payment.provider.domain.ProviderEvent;
import com.safostudio.payment.provider.repository.ProviderInboxRepository;
import com.safostudio.payment.provider.service.MockWebhookGateway;
import com.safostudio.payment.provider.service.ProviderInbox;
import com.safostudio.payment.provider.service.ProviderWebhookIntake;
import com.safostudio.payment.shared.rls.RlsDataSource;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Actor;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContext.Scope;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "spring.config.location=classpath:application-access-test.yaml")
@ActiveProfiles("access-test")
class ProviderInboxIT {
  private static final String PERMISSION = "platform:provider_event:ingest";
  private static final String HASH = "a".repeat(64);

  @Value("${spring.flyway.url}")
  String database;

  @Value("${spring.flyway.user}")
  String ownerUser;

  @Value("${spring.flyway.password}")
  String ownerPassword;

  @Value("${spring.datasource.password}")
  String runtimePassword;

  @Autowired ProviderInbox inbox;
  @Autowired MockWebhookGateway mockGateway;
  @Autowired CryptoService crypto;
  @Autowired ExecutionTransactions tx;
  @Autowired JdbcTemplate jdbc;
  UUID entity;
  UUID account;
  UUID otherAccount;
  UUID grant;
  UUID service;
  ExecutionContext execution;

  @BeforeEach
  void fixture() throws Exception {
    assertTrue(database.endsWith("/payment_test"));
    entity = UUID.randomUUID();
    account = UUID.randomUUID();
    otherAccount = UUID.randomUUID();
    grant = UUID.randomUUID();
    service = UUID.randomUUID();
    try (var connection = owner()) {
      connection.setAutoCommit(false);
      sql(connection, "INSERT INTO platform_entities(id,name) VALUES(?,'Inbox fixture')", entity);
      for (UUID id : new UUID[] {account, otherAccount})
        sql(
            connection,
            "INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region) VALUES(?,?,'SANDBOX','10000000-0000-0000-0000-000000000002',true,'LOCAL')",
            id,
            entity);
      sql(
          connection,
          "INSERT INTO service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at) VALUES(?,'PLATFORM',?,?,'SANDBOX',?,ARRAY[?]::text[],now()+interval '1 hour')",
          grant,
          entity,
          entity,
          service,
          PERMISSION);
      connection.commit();
    }
    execution = context(Scope.PLATFORM, Actor.SERVICE, entity, Environment.SANDBOX, 0);
  }

  @Test
  void receiptIsCommittedAndDuplicatesCompareFactsRatherThanRawSerialization() {
    var event = success("event-1", "charge-1");
    UUID id = receive(account, event, HASH);
    // A separate transaction sees the receipt before a transport could acknowledge it.
    assertEquals("RECEIVED", row(id).get("status"));
    assertEquals(id, receive(account, event, "b".repeat(64)));
    assertEquals(2L, row(id).get("delivery_count"));
    assertEquals(HASH, row(id).get("first_payload_hash"));
    UUID separateAccount = receive(otherAccount, event, HASH);
    assertNotEquals(id, separateAccount);
  }

  @Test
  void conflictingDeliveryQuarantinesAndPreservesOriginalEvidencePermanently() {
    UUID id = receive(account, success("event-1", "charge-1"), HASH);
    assertEquals(id, receive(account, success("event-1", "charge-2"), "b".repeat(64)));
    assertEquals("QUARANTINED", row(id).get("status"));
    assertEquals("EVENT_ID_CONFLICT", row(id).get("quarantine_reason"));
    assertEquals("charge-1", row(id).get("result_reference"));
    receive(account, success("event-1", "charge-1"), HASH);
    assertEquals("QUARANTINED", row(id).get("status"));
    assertEquals(3L, row(id).get("delivery_count"));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                execution, () -> jdbc.update("DELETE FROM provider_event_inbox WHERE id=?", id)));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                execution,
                () ->
                    jdbc.update(
                        "UPDATE provider_event_inbox SET status='RECEIVED' WHERE id=?", id)));
    var immutableFailure =
        assertThrows(
            SQLException.class,
            () -> {
              try (var connection = owner()) {
                sql(
                    connection,
                    "UPDATE provider_event_inbox SET result_reference='overwritten' WHERE id=?",
                    id);
              }
            });
    assertEquals("23514", immutableFailure.getSQLState());
  }

  @Test
  void unsupportedAuthenticatedEventsAreDurableButCannotBecomePaymentEvidence() {
    UUID id =
        receive(
            account,
            new ProviderEvent("event-1", "unmapped.event", "object-1", null, null, null),
            HASH);
    assertEquals("QUARANTINED", row(id).get("status"));
    assertEquals("UNSUPPORTED_EVENT", row(id).get("quarantine_reason"));
    assertNull(row(id).get("operation"));
  }

  @Test
  void concurrentRedeliveryCreatesOneReceipt() throws Exception {
    var connections =
        new RlsDataSource(new DriverManagerDataSource(database, "app_user", runtimePassword));
    var concurrentInbox =
        new ProviderInbox(
            new ExecutionTransactions(new DataSourceTransactionManager(connections)),
            new ProviderInboxRepository(new JdbcTemplate(connections)));
    var start = new CountDownLatch(1);
    var event = success("concurrent", "charge-1");
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var results = new ArrayList<Future<UUID>>();
      for (int i = 0; i < 6; i++)
        results.add(
            executor.submit(
                () -> {
                  if (!start.await(10, TimeUnit.SECONDS))
                    throw new IllegalStateException("No start");
                  return ExecutionContexts.call(
                      execution, () -> concurrentInbox.persistVerified(account, event, HASH));
                }));
      start.countDown();
      UUID id = results.getFirst().get(15, TimeUnit.SECONDS);
      for (var result : results) assertEquals(id, result.get(15, TimeUnit.SECONDS));
      assertEquals(6L, row(id).get("delivery_count"));
    }
  }

  @Test
  void authorizationUsesCurrentScopedServiceGrantAndDoesNotGrantAdminBypass() throws Exception {
    UUID id = receive(account, success("event-1", "charge-1"), HASH);
    var human = context(Scope.PLATFORM, Actor.USER, entity, Environment.SANDBOX, 0);
    assertThrows(
        AccessDeniedException.class,
        () ->
            ExecutionContexts.call(
                human, () -> inbox.persistVerified(account, success("human", "charge"), HASH)));
    assertTrue(
        tx.read(human, () -> jdbc.queryForList("SELECT * FROM provider_event_inbox")).isEmpty());
    for (var wrong :
        new ExecutionContext[] {
          context(Scope.PLATFORM, Actor.SERVICE, UUID.randomUUID(), Environment.SANDBOX, 0),
          context(Scope.PLATFORM, Actor.SERVICE, entity, Environment.LIVE, 0),
          context(Scope.PLATFORM, Actor.SERVICE, entity, Environment.SANDBOX, 1)
        }) {
      assertThrows(
          DataAccessException.class,
          () ->
              ExecutionContexts.call(
                  wrong, () -> inbox.persistVerified(account, success("wrong", "charge"), HASH)));
      assertTrue(
          tx.read(wrong, () -> jdbc.queryForList("SELECT * FROM provider_event_inbox")).isEmpty());
    }
    assertThrows(
        DataAccessException.class,
        () -> receive(UUID.randomUUID(), success("missing", "charge"), HASH));
    try (var connection = owner()) {
      sql(connection, "UPDATE service_grants SET revoked_at=now() WHERE id=?", grant);
    }
    assertThrows(
        DataAccessException.class, () -> receive(account, success("revoked", "charge"), HASH));
    assertTrue(
        tx.read(
                execution,
                () -> jdbc.queryForList("SELECT * FROM provider_event_inbox WHERE id=?", id))
            .isEmpty());
  }

  @Test
  void intakeCannotReturnAnUncommittedReceiptAndInvalidSqlEvidenceIsRejected() {
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.write(
                execution,
                () -> inbox.persistVerified(account, success("nested", "charge"), HASH)));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                execution,
                () ->
                    jdbc.queryForObject(
                        "SELECT provider_event_receive(?,?,'event',NULL,NULL,'SALE','NOT_EXECUTED',NULL,'ABSENT',?)",
                        UUID.class,
                        account,
                        "invalid",
                        HASH)));
    assertEquals(
        0,
        tx.read(
            execution,
            () ->
                jdbc.queryForObject(
                    "SELECT count(*) FROM provider_event_inbox WHERE provider_account_id=?",
                    Integer.class,
                    account)));
  }

  @Test
  void boundedIntakeVerifiesOriginalBytesAndCommitsTheirHashBeforeReturning() throws Exception {
    byte[] original = "abc".getBytes(StandardCharsets.UTF_8);
    var intake =
        new ProviderWebhookIntake(
            inbox,
            (bytes, headers) -> {
              assertArrayEquals(original, bytes);
              assertEquals(List.of("signature-1", "signature-2"), headers.get("Signature"));
              assertThrows(
                  UnsupportedOperationException.class,
                  () -> headers.put("extra", List.of("value")));
              assertThrows(
                  UnsupportedOperationException.class, () -> headers.get("Signature").add("extra"));
              bytes[0] = 0;
              return new ProviderWebhookIntake.VerifiedDelivery(
                  account, success("raw-bytes", "charge"));
            },
            3);
    UUID id =
        ExecutionContexts.call(
            execution,
            () -> {
              try {
                return intake.receive(
                    new ByteArrayInputStream(original),
                    Map.of("Signature", List.of("signature-1", "signature-2")));
              } catch (IOException failure) {
                throw new IllegalStateException(failure);
              }
            });
    assertEquals(
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        row(id).get("first_payload_hash"));
    assertEquals("RECEIVED", row(id).get("status"));
  }

  @Test
  void failedVerificationAndOversizedOrUnreadableDeliveriesNeverPersist() {
    var verifications = new AtomicInteger();
    var intake =
        new ProviderWebhookIntake(
            inbox,
            (bytes, headers) -> {
              verifications.incrementAndGet();
              throw new AccessDeniedException("Invalid signature");
            },
            3);
    ExecutionContexts.call(
        execution,
        () -> {
          assertThrows(
              AccessDeniedException.class,
              () -> intake.receive(new ByteArrayInputStream(new byte[] {1}), Map.of()));
          var oversized = new ByteArrayInputStream(new byte[] {1, 2, 3, 4, 5});
          assertThrows(IllegalArgumentException.class, () -> intake.receive(oversized, Map.of()));
          assertEquals(1, oversized.available());
          assertThrows(
              IllegalArgumentException.class,
              () -> intake.receive(InputStream.nullInputStream(), Map.of()));
          assertThrows(
              IOException.class,
              () ->
                  intake.receive(
                      new InputStream() {
                        @Override
                        public int read() throws IOException {
                          throw new IOException("Read failed");
                        }
                      },
                      Map.of()));
          return null;
        });
    assertEquals(1, verifications.get());
    assertEquals(
        0,
        tx.read(
            execution,
            () ->
                jdbc.queryForObject(
                    "SELECT count(*) FROM provider_event_inbox WHERE provider_account_id=?",
                    Integer.class,
                    account)));
  }

  @Test
  void headerBoundsAndInheritedTransactionsRejectBeforeVerification() {
    var verifications = new AtomicInteger();
    var intake =
        new ProviderWebhookIntake(
            inbox,
            (bytes, headers) -> {
              verifications.incrementAndGet();
              return new ProviderWebhookIntake.VerifiedDelivery(
                  account, success("headers", "charge"));
            },
            3);
    ExecutionContexts.call(
        execution,
        () -> {
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  intake.receive(
                      new ByteArrayInputStream(new byte[] {1}),
                      Map.of("Signature", List.of("x".repeat(8193)))));
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  intake.receive(
                      new ByteArrayInputStream(new byte[] {1}),
                      Map.of("Signature", java.util.Collections.nCopies(17, "x"))));
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  intake.receive(
                      new ByteArrayInputStream(new byte[] {1}),
                      Map.of("One", List.of("x".repeat(8192)), "Two", List.of("x".repeat(8192)))));
          return null;
        });
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.write(
                execution,
                () -> {
                  try {
                    return intake.receive(new ByteArrayInputStream(new byte[] {1}), Map.of());
                  } catch (IOException failure) {
                    throw new IllegalStateException(failure);
                  }
                }));
    assertEquals(0, verifications.get());
  }

  @Test
  void successfulVerificationCannotAcknowledgeAFailedStorageTransaction() throws Exception {
    var intake =
        new ProviderWebhookIntake(
            inbox,
            (bytes, headers) ->
                new ProviderWebhookIntake.VerifiedDelivery(
                    account, success("revoked-webhook", "charge")),
            3);
    try (var connection = owner()) {
      sql(connection, "UPDATE service_grants SET revoked_at=now() WHERE id=?", grant);
    }
    ExecutionContexts.call(
        execution,
        () -> {
          assertThrows(
              DataAccessException.class,
              () -> intake.receive(new ByteArrayInputStream(new byte[] {1}), Map.of()));
          return null;
        });
    try (var connection = owner();
        var statement =
            connection.prepareStatement(
                "SELECT count(*) FROM provider_event_inbox WHERE provider_account_id=?")) {
      statement.setObject(1, account);
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next());
        assertEquals(0, rows.getInt(1));
      }
    }
  }

  private java.util.Map<String, Object> row(UUID id) {
    return tx.read(
        execution, () -> jdbc.queryForMap("SELECT * FROM provider_event_inbox WHERE id=?", id));
  }

  @Test
  void realMockProtocolDecryptsOnlyTheExactRootSigningKeyAndPersistsAuthenticatedBytes()
      throws Exception {
    UUID mockRoot = mockAccount();
    byte[] body = mockBody(mockRoot);
    var headers = mockHeaders(mockRoot, body);
    UUID receipt =
        ExecutionContexts.call(
            execution,
            () -> {
              try {
                return mockGateway.receive(
                    mockRoot, "atlas-card", new ByteArrayInputStream(body), headers);
              } catch (IOException failure) {
                throw new IllegalStateException(failure);
              }
            });
    assertEquals("RECEIVED", row(receipt).get("status"));
    assertEquals(mockRoot, row(receipt).get("provider_account_id"));
    assertEquals("SALE", row(receipt).get("operation"));
    assertEquals("mock-event", row(receipt).get("provider_event_id"));
    try (var connection = owner();
        var statement =
            connection.prepareStatement(
                "SELECT count(*) FROM audit_log WHERE subject_id=? AND action='MOCK_WEBHOOK_SECRET_USED'")) {
      statement.setObject(1, mockRoot);
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next());
        assertEquals(3, rows.getInt(1));
      }
    }
    try (var connection = owner()) {
      sql(
          connection,
          "UPDATE service_grants SET permissions=ARRAY['platform:provider_event:ingest','platform:provider_event:process'],version=version+1 WHERE id=?",
          grant);
    }
    var processorContext =
        new ExecutionContext(
            Scope.PLATFORM,
            Actor.SERVICE,
            service,
            null,
            0,
            null,
            entity,
            Environment.SANDBOX,
            Set.of(PERMISSION, "platform:provider_event:process"),
            1,
            "mock-processing",
            null,
            grant,
            null,
            null,
            null);
    ExecutionContexts.call(
        processorContext,
        () -> {
          assertThrows(
              MockWebhookGateway.RetryRequired.class,
              () ->
                  mockGateway.receive(
                      mockRoot, "atlas-card", new ByteArrayInputStream(body), headers));
          return null;
        });
    assertEquals(
        "RETRY",
        tx.read(
            processorContext,
            () ->
                jdbc.queryForObject(
                    "SELECT status FROM provider_event_inbox WHERE id=?", String.class, receipt)));
    assertEquals(
        1,
        tx.read(
            processorContext,
            () ->
                jdbc.queryForObject(
                    "SELECT count(*) FROM provider_event_inbox WHERE provider_account_id=?",
                    Integer.class,
                    mockRoot)));
  }

  @Test
  void invalidMockSignatureWrongProviderAndRevokedKeyCannotCreateReceipts() throws Exception {
    UUID mockRoot = mockAccount();
    byte[] body = mockBody(mockRoot);
    var headers = mockHeaders(mockRoot, body);
    byte[] changed = body.clone();
    changed[0] = ' ';
    ExecutionContexts.call(
        execution,
        () -> {
          assertThrows(
              AccessDeniedException.class,
              () ->
                  mockGateway.receive(
                      mockRoot, "atlas-card", new ByteArrayInputStream(changed), headers));
          assertThrows(
              DataAccessException.class,
              () ->
                  mockGateway.receive(
                      mockRoot, "summit-pay", new ByteArrayInputStream(body), headers));
          return null;
        });
    try (var connection = owner()) {
      sql(
          connection,
          "UPDATE provider_credentials SET revoked_at=now() WHERE provider_account_id=?",
          mockRoot);
    }
    ExecutionContexts.call(
        execution,
        () -> {
          assertThrows(
              DataAccessException.class,
              () ->
                  mockGateway.receive(
                      mockRoot, "atlas-card", new ByteArrayInputStream(body), headers));
          return null;
        });
    assertEquals(
        0,
        tx.read(
            execution,
            () ->
                jdbc.queryForObject(
                    "SELECT count(*) FROM provider_event_inbox WHERE provider_account_id=?",
                    Integer.class,
                    mockRoot)));
  }

  private UUID mockAccount() throws Exception {
    UUID mockRoot = UUID.randomUUID();
    var encrypted =
        crypto.encrypt(
            "local-demo-signing-secret-12345678901234567890",
            entity + "/SANDBOX/" + mockRoot + "/webhook_secret");
    try (var connection = owner()) {
      connection.setAutoCommit(false);
      sql(
          connection,
          "INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region) VALUES(?,?,'SANDBOX','10000000-0000-0000-0000-000000000011',true,'LOCAL')",
          mockRoot,
          entity);
      sql(
          connection,
          "INSERT INTO provider_credentials(platform_entity_id,environment,provider_account_id,credential_key,ciphertext,key_version) VALUES(?,'SANDBOX',?,'webhook_secret',?,?)",
          entity,
          mockRoot,
          encrypted.ciphertext(),
          encrypted.keyVersion());
      connection.commit();
    }
    return mockRoot;
  }

  @Test
  void signingKeyRevokedAfterDecryptCannotCommitAReceipt() throws Exception {
    UUID mockRoot = mockAccount();
    byte[] body = mockBody(mockRoot);
    var headers = mockHeaders(mockRoot, body);
    var rotatingStream =
        new ByteArrayInputStream(body) {
          @Override
          public byte[] readNBytes(int length) throws IOException {
            try (var connection = owner()) {
              sql(
                  connection,
                  "UPDATE provider_credentials SET revoked_at=now(),version=version+1 WHERE provider_account_id=?",
                  mockRoot);
            } catch (Exception failure) {
              throw new IllegalStateException(failure);
            }
            return super.readNBytes(length);
          }
        };
    ExecutionContexts.call(
        execution,
        () -> {
          assertThrows(
              DataAccessException.class,
              () -> mockGateway.receive(mockRoot, "atlas-card", rotatingStream, headers));
          return null;
        });
    assertEquals(
        0,
        tx.read(
            execution,
            () ->
                jdbc.queryForObject(
                    "SELECT count(*) FROM provider_event_inbox WHERE provider_account_id=?",
                    Integer.class,
                    mockRoot)));
  }

  private byte[] mockBody(UUID mockRoot) {
    return ("{\"eventId\":\"mock-event\",\"accountId\":\""
            + mockRoot
            + "\",\"provider\":\"atlas-card\",\"operationId\":\""
            + UUID.randomUUID()
            + "\",\"kind\":\"SALE\",\"reference\":\"remote\",\"outcome\":\"CONFIRMED_SUCCESS\",\"code\":null}")
        .getBytes(StandardCharsets.UTF_8);
  }

  private Map<String, List<String>> mockHeaders(UUID mockRoot, byte[] body) throws Exception {
    long timestamp = System.currentTimeMillis() / 1000;
    var mac = javax.crypto.Mac.getInstance("HmacSHA256");
    mac.init(
        new javax.crypto.spec.SecretKeySpec(
            "local-demo-signing-secret-12345678901234567890".getBytes(StandardCharsets.UTF_8),
            "HmacSHA256"));
    mac.update((timestamp + ".atlas-card." + mockRoot + ".").getBytes(StandardCharsets.UTF_8));
    return Map.of(
        "X-Mock-Provider",
        List.of("atlas-card"),
        "X-Mock-Account",
        List.of(mockRoot.toString()),
        "X-Mock-Timestamp",
        List.of(Long.toString(timestamp)),
        "X-Mock-Signature",
        List.of("v1=" + java.util.HexFormat.of().formatHex(mac.doFinal(body))));
  }

  private UUID receive(UUID target, ProviderEvent event, String hash) {
    return ExecutionContexts.call(execution, () -> inbox.persistVerified(target, event, hash));
  }

  private static ProviderEvent success(String id, String reference) {
    return new ProviderEvent(
        id,
        "payment.completed",
        reference,
        null,
        Operation.SALE,
        ProviderResult.succeeded(reference));
  }

  private ExecutionContext context(
      Scope scope, Actor actor, UUID platform, Environment env, long version) {
    return new ExecutionContext(
        scope,
        actor,
        service,
        null,
        0,
        null,
        platform,
        env,
        Set.of(PERMISSION),
        version,
        "inbox-fixture",
        null,
        actor == Actor.SERVICE ? grant : null,
        null,
        null,
        null);
  }

  private Connection owner() throws Exception {
    return DriverManager.getConnection(database, ownerUser, ownerPassword);
  }

  private static void sql(Connection connection, String query, Object... args) throws Exception {
    try (var statement = connection.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      statement.executeUpdate();
    }
  }
}
