package com.safostudio.mockpsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.mockpsp.Contracts.Account;
import com.safostudio.mockpsp.Contracts.Provider;
import com.safostudio.mockpsp.Contracts.Provision;
import com.safostudio.mockpsp.Contracts.Rejected;
import com.safostudio.mockpsp.Contracts.Request;
import com.safostudio.mockpsp.Contracts.Scenario;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class MockStoreTest {
  private static final String KEY = "local-demo-api-key-123456";
  private static final String SECRET = "local-demo-webhook-secret-12345678901234567890";
  private static final long NOW = 1700000000000L;
  @TempDir Path directory;
  MockStore store;
  Map<String, Account> accounts;

  @BeforeEach
  void fixture() throws Exception {
    store = new MockStore(directory.resolve("state.json"), "http://127.0.0.1:18090");
    accounts = new HashMap<>();
    for (var provider : Provider.values()) {
      var id = UUID.randomUUID();
      store.provision(
          provider.key, new Provision(id, KEY, SECRET, "http://127.0.0.1:18091/webhook"));
      accounts.put(provider.key, store.authenticate(provider.key, id, KEY));
    }
  }

  @AfterEach
  void close() throws Exception {
    if (store != null) store.close();
  }

  @Test
  void fourProvidersExposeDistinctCommonPaymentMethodsAndIndependentBooks() {
    assertEquals(4, Provider.values().length);
    for (var provider : Provider.values()) {
      var account = accounts.get(provider.key);
      for (var method : provider.methods) {
        var result =
            store.submit(account, request("SALE", null, "100", method, Scenario.SUCCESS), NOW);
        assertEquals("CONFIRMED_SUCCESS", result.reply().outcome());
        assertTrue(result.reply().reference().startsWith(provider.key + "-sale-"));
      }
      assertEquals(provider.methods.size(), store.operations(account, NOW).size());
    }
    assertThrows(
        Rejected.class,
        () ->
            store.submit(
                accounts.get("river-bank"),
                request("SALE", null, "100", "CARD", Scenario.SUCCESS),
                NOW));
  }

  @Test
  void replaySurvivesRestartAndChangedAmountOrKindCannotReuseAKey() throws Exception {
    var account = accounts.get("atlas-card");
    var command = request("SALE", null, "100.0000", "CARD", Scenario.SUCCESS);
    var original = store.submit(account, command, NOW).reply();
    store.close();
    store = new MockStore(directory.resolve("state.json"), "http://127.0.0.1:18090");
    assertEquals(original, store.submit(account, command, NOW + 1000).reply());
    var changed =
        new Request(
            command.operationId(),
            "SALE",
            null,
            "101",
            "USD",
            "CARD",
            command.metadata(),
            Scenario.SUCCESS);
    assertEquals(
        409, assertThrows(Rejected.class, () -> store.submit(account, changed, NOW)).status);
    assertEquals(1, store.operations(account, NOW).size());
    assertFalse(Files.readString(directory.resolve("state.json")).contains(KEY));
  }

  @Test
  void statusDistinguishesAnAbsentKeyFromPermanentNonExecutionAcrossRestart() throws Exception {
    var account = accounts.get("atlas-card");
    var command = request("SALE", null, "100", "CARD", Scenario.FENCED_NON_EXECUTION);
    assertEquals("UNKNOWN", store.status(account, command.operationId(), NOW).outcome());
    var rejected = store.submit(account, command, NOW).reply();
    assertEquals("NOT_EXECUTED", rejected.outcome());
    assertNull(rejected.reference());

    store.close();
    store = new MockStore(directory.resolve("state.json"), "http://127.0.0.1:18090");
    assertEquals(rejected, store.status(account, command.operationId(), NOW));
    assertEquals(rejected, store.submit(account, command, NOW + 1000).reply());
    var delayed =
        new Request(
            command.operationId(),
            "SALE",
            null,
            "100",
            "USD",
            "CARD",
            command.metadata(),
            Scenario.SUCCESS);
    assertEquals(
        "IDEMPOTENCY_CONFLICT",
        assertThrows(Rejected.class, () -> store.submit(account, delayed, NOW + 1000)).code);
    assertEquals(
        "FINAL_OUTCOME_IMMUTABLE",
        assertThrows(
                Rejected.class,
                () -> store.complete(account, command.operationId(), true, NOW + 1000))
            .code);
    assertEquals(0, store.report(account, NOW - 1, NOW + 1, UUID.randomUUID(), 0, 10).total());
  }

  @Test
  void partialRefundsTenTwentySeventyConsumeExactlyTheOriginalCharge() {
    assertThrows(Rejected.class, () -> request("SALE", null, "0.001", "CARD", Scenario.SUCCESS));
    assertThrows(
        Rejected.class, () -> request("REFUND", "source", "1.001", "CARD", Scenario.SUCCESS));
    var account = accounts.get("atlas-card");
    var sale =
        store.submit(account, request("SALE", null, "100", "CARD", Scenario.SUCCESS), NOW).reply();
    for (String amount : new String[] {"10", "20", "70"})
      assertEquals(
          "CONFIRMED_SUCCESS",
          store
              .submit(
                  account,
                  request("REFUND", sale.reference(), amount, "CARD", Scenario.SUCCESS),
                  NOW)
              .reply()
              .outcome());
    assertEquals(
        "REFUND_CAPACITY_EXCEEDED",
        assertThrows(
                Rejected.class,
                () ->
                    store.submit(
                        account,
                        request("REFUND", sale.reference(), "0.01", "CARD", Scenario.SUCCESS),
                        NOW))
            .code);
    assertEquals(4, store.operations(account, NOW).size());
  }

  @Test
  void competingSixtiesCannotExceedOneHundred() throws Exception {
    var account = accounts.get("atlas-card");
    var sale =
        store.submit(account, request("SALE", null, "100", "CARD", Scenario.SUCCESS), NOW).reply();
    var gate = new CountDownLatch(1);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var action =
          (java.util.concurrent.Callable<Boolean>)
              () -> {
                if (!gate.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("No start");
                try {
                  store.submit(
                      account,
                      request("REFUND", sale.reference(), "60", "CARD", Scenario.SUCCESS),
                      NOW);
                  return true;
                } catch (Rejected conflict) {
                  assertEquals("REFUND_CAPACITY_EXCEEDED", conflict.code);
                  return false;
                }
              };
      var first = pool.submit(action);
      var second = pool.submit(action);
      gate.countDown();
      assertNotEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
    }
    assertEquals(2, store.operations(account, NOW).size());
  }

  @Test
  void pendingRefundHoldsCapacityAndDeclineReleasesItWithoutChangingOriginalSale() {
    var account = accounts.get("atlas-card");
    var sale =
        store.submit(account, request("SALE", null, "100", "CARD", Scenario.SUCCESS), NOW).reply();
    var refund =
        store
            .submit(
                account, request("REFUND", sale.reference(), "60", "CARD", Scenario.PENDING), NOW)
            .reply();
    assertThrows(
        Rejected.class,
        () ->
            store.submit(
                account, request("REFUND", sale.reference(), "60", "CARD", Scenario.SUCCESS), NOW));
    store.complete(account, refund.operationId(), false, NOW + 500);
    assertEquals(
        "CONFIRMED_SUCCESS",
        store
            .submit(
                account, request("REFUND", sale.reference(), "100", "CARD", Scenario.SUCCESS), NOW)
            .reply()
            .outcome());
    assertEquals("CONFIRMED_SUCCESS", store.status(account, sale.operationId(), NOW).outcome());
    assertThrows(
        Rejected.class, () -> store.complete(account, refund.operationId(), true, NOW + 1000));
  }

  @Test
  void sourceAccountCurrencyMethodAndMerchantBindingMustMatch() {
    var account = accounts.get("summit-pay");
    var sale =
        store.submit(account, request("SALE", null, "100", "CARD", Scenario.SUCCESS), NOW).reply();
    assertThrows(
        Rejected.class,
        () ->
            store.submit(
                accounts.get("atlas-card"),
                request("REFUND", sale.reference(), "10", "CARD", Scenario.SUCCESS),
                NOW));
    assertThrows(
        Rejected.class,
        () ->
            store.submit(
                account,
                request("REFUND", sale.reference(), "10", "WALLET", Scenario.SUCCESS),
                NOW));
    assertThrows(
        Rejected.class,
        () ->
            store.submit(
                account,
                new Request(
                    UUID.randomUUID(),
                    "REFUND",
                    sale.reference(),
                    "10",
                    "EUR",
                    "CARD",
                    Map.of("bindingId", "merchant-A"),
                    Scenario.SUCCESS),
                NOW));
    assertThrows(
        Rejected.class,
        () ->
            store.submit(
                account,
                new Request(
                    UUID.randomUUID(),
                    "REFUND",
                    sale.reference(),
                    "10",
                    "USD",
                    "CARD",
                    Map.of("bindingId", "merchant-B"),
                    Scenario.SUCCESS),
                NOW));
    assertEquals(1, store.operations(account, NOW).size());
  }

  @Test
  void timeoutAfterAcceptAndLostCallbackAreRecoveredByTheSameOperationKey() {
    var account = accounts.get("atlas-card");
    var command = request("SALE", null, "100", "CARD", Scenario.TIMEOUT_AFTER_ACCEPT);
    var result = store.submit(account, command, NOW);
    assertTrue(result.lostResponse());
    assertEquals("CONFIRMED_SUCCESS", store.status(account, command.operationId(), NOW).outcome());
    assertFalse(store.submit(account, command, NOW + 1000).lostResponse());
    assertEquals(
        result.reply().reference(), store.status(account, command.operationId(), NOW).reference());
    var wallet = accounts.get("orbit-wallet");
    var lost =
        store
            .submit(wallet, request("SALE", null, "5", "WALLET", Scenario.LOST_CALLBACK), NOW)
            .reply();
    assertEquals("CONFIRMED_SUCCESS", store.status(wallet, lost.operationId(), NOW).outcome());
    assertTrue(store.deliveries(wallet).isEmpty());
  }

  @Test
  void preAcceptanceFailureHasNoOperationAndAbsenceDoesNotInventAuthoritativeNonExecution() {
    var account = accounts.get("atlas-card");
    var command = request("SALE", null, "100", "CARD", Scenario.TRANSIENT_BEFORE_ACCEPT);
    assertTrue(store.submit(account, command, NOW).transientFailure());
    assertTrue(store.operations(account, NOW).isEmpty());
    assertEquals("UNKNOWN", store.status(account, command.operationId(), NOW).outcome());
    assertEquals(
        "MOCK_OPERATION_NOT_FOUND", store.status(account, command.operationId(), NOW).code());
  }

  @Test
  void hostedActionCollectsNoCardDataAndRequiresItsOpaqueExpiringToken() {
    var account = accounts.get("atlas-card");
    var result =
        store
            .submit(account, request("SALE", null, "100", "CARD", Scenario.CUSTOMER_ACTION), NOW)
            .reply();
    assertEquals("CUSTOMER_ACTION", result.outcome());
    assertNotNull(result.actionUrl());
    UUID token =
        UUID.fromString(result.actionUrl().substring(result.actionUrl().lastIndexOf('/') + 1));
    assertThrows(Rejected.class, () -> store.checkout(UUID.randomUUID(), NOW));
    assertEquals("CONFIRMED_SUCCESS", store.completeCheckout(token, true, NOW + 1000).outcome());
    assertThrows(Rejected.class, () -> store.completeCheckout(token, false, NOW + 2000));
    assertThrows(Rejected.class, () -> store.checkout(token, NOW + 900001));
  }

  @Test
  void checkoutExpirySurvivesRestartAndPreventsLateApproval() throws Exception {
    var account = accounts.get("atlas-card");
    var command = request("SALE", null, "100", "CARD", Scenario.CUSTOMER_ACTION);
    var initial = store.submit(account, command, NOW).reply();
    UUID token =
        UUID.fromString(initial.actionUrl().substring(initial.actionUrl().lastIndexOf('/') + 1));
    var original = store.claimDelivery(NOW);
    store.deliveryResult(original, true, NOW);
    long expires = NOW + 900_000;
    assertEquals(
        "CUSTOMER_ACTION", store.status(account, command.operationId(), expires - 1).outcome());

    store.close();
    store = new MockStore(directory.resolve("state.json"), "http://127.0.0.1:18090");
    store.advance(expires);
    var expired = store.status(account, command.operationId(), expires);
    assertEquals("FINAL_DECLINE", expired.outcome());
    assertEquals("MOCK_CHECKOUT_EXPIRED", expired.code());
    assertEquals(initial.reference(), expired.reference());
    assertNull(expired.actionUrl());
    assertThrows(Rejected.class, () -> store.completeCheckout(token, true, expires));
    assertThrows(
        Rejected.class, () -> store.complete(account, command.operationId(), true, expires));
    assertEquals(expired, store.submit(account, command, expires + 1).reply());

    var callback = store.claimDelivery(expires);
    var event = new ObjectMapper().readValue(callback.body(), Contracts.Event.class);
    assertEquals(command.operationId(), event.operationId());
    assertEquals("FINAL_DECLINE", event.outcome());
    assertEquals("MOCK_CHECKOUT_EXPIRED", event.code());
    store.deliveryResult(callback, true, expires);
    store.advance(expires + 1000);
    assertEquals(2, store.deliveries(account).size());
  }

  @Test
  void queryingAtTheCheckoutDeadlineExpiresItWithoutWaitingForTheScheduler() {
    var account = accounts.get("atlas-card");
    var command = request("SALE", null, "100", "CARD", Scenario.CUSTOMER_ACTION);
    store.submit(account, command, NOW);
    var result = store.status(account, command.operationId(), NOW + 900_000);
    assertEquals("MOCK_CHECKOUT_EXPIRED", result.code());
    assertNull(result.actionUrl());
    assertEquals(result, store.operations(account, NOW + 900_000).getFirst());
  }

  @Test
  void duplicateDeliveryHasOneProviderEventIdAndPreservesOriginalBody() {
    var account = accounts.get("atlas-card");
    store.submit(account, request("SALE", null, "100", "CARD", Scenario.DUPLICATE_CALLBACK), NOW);
    var first = store.claimDelivery(NOW);
    var second = store.claimDelivery(NOW + 1000);
    assertNotNull(first);
    assertNotNull(second);
    assertNotEquals(first.id(), second.id());
    assertEquals(first.body(), second.body());
    store.deliveryResult(first, true, NOW + 1000);
    store.deliveryResult(second, true, NOW + 1000);
    assertEquals(2, store.deliveries(account).size());
  }

  @Test
  void duplicateOutcomeCanArriveWithDifferentProviderEventIds() {
    var account = accounts.get("atlas-card");
    var command = request("SALE", null, "100", "CARD", Scenario.DUPLICATE_CALLBACK_NEW_EVENT_ID);
    store.submit(account, command, NOW);
    var json = new ObjectMapper();
    var first = json.readValue(store.claimDelivery(NOW).body(), Contracts.Event.class);
    var second = json.readValue(store.claimDelivery(NOW + 1000).body(), Contracts.Event.class);
    assertNotEquals(first.eventId(), second.eventId());
    assertEquals(command.operationId(), second.operationId());
    assertEquals(first.reference(), second.reference());
    assertEquals(first.outcome(), second.outcome());
    assertEquals(first.amount(), second.amount());
    assertEquals(first.currency(), second.currency());
  }

  @Test
  void outOfOrderDeliveryCanArriveAfterSuccessWithoutRegressingProviderState() {
    var account = accounts.get("river-bank");
    var result =
        store
            .submit(
                account, request("SALE", null, "100", "BANK_TRANSFER", Scenario.OUT_OF_ORDER), NOW)
            .reply();
    assertNull(store.claimDelivery(NOW));
    store.advance(NOW + 2000);
    var success = store.claimDelivery(NOW + 2000);
    assertTrue(success.body().contains("CONFIRMED_SUCCESS"));
    store.deliveryResult(success, true, NOW + 2000);
    var stale = store.claimDelivery(NOW + 4000);
    assertTrue(stale.body().contains("PENDING"));
    assertEquals("CONFIRMED_SUCCESS", store.status(account, result.operationId(), NOW).outcome());
  }

  @Test
  void leasedDeliverySurvivesRestartAndStaleCompletionCannotAcknowledgeANewerClaim()
      throws Exception {
    var account = accounts.get("atlas-card");
    store.submit(account, request("SALE", null, "100", "CARD", Scenario.SUCCESS), NOW);
    var first = store.claimDelivery(NOW);
    store.close();
    store = new MockStore(directory.resolve("state.json"), "http://127.0.0.1:18090");
    assertNull(store.claimDelivery(NOW + 1000));
    var reclaimed = store.claimDelivery(NOW + 15000);
    assertEquals(first.id(), reclaimed.id());
    assertEquals(2, reclaimed.attempts());
    store.deliveryResult(first, true, NOW + 15000);
    assertEquals(false, store.deliveries(account).getFirst().get("delivered"));
    store.deliveryResult(reclaimed, true, NOW + 15000);
    assertEquals(true, store.deliveries(account).getFirst().get("delivered"));
  }

  @Test
  void failedCallbacksBackOffAndCanBeExplicitlyRedeliveredWithTheSameEvent() {
    var account = accounts.get("atlas-card");
    store.submit(account, request("SALE", null, "100", "CARD", Scenario.SUCCESS), NOW);
    long now = NOW;
    var first = store.claimDelivery(now);
    var current = first;
    for (int attempt = 1; attempt <= 12; attempt++) {
      assertEquals(attempt, current.attempts());
      store.deliveryResult(current, false, now);
      assertNull(store.claimDelivery(now));
      now += 60000;
      if (attempt < 12) current = store.claimDelivery(now);
    }
    assertEquals(true, store.deliveries(account).getFirst().get("dead"));
    store.redeliver(account, first.id(), now);
    var replay = store.claimDelivery(now);
    assertEquals(first.body(), replay.body());
    assertNotEquals(first.id(), replay.id());
  }

  @Test
  void credentialsAccountIsolationAndLocalOnlyCallbackPolicyAreEnforced() {
    var account = accounts.get("atlas-card");
    assertThrows(Rejected.class, () -> store.authenticate("atlas-card", account.id(), "wrong"));
    assertThrows(Rejected.class, () -> store.authenticate("river-bank", account.id(), KEY));
    assertThrows(Rejected.class, () -> store.authenticate("atlas-card", UUID.randomUUID(), KEY));
    for (String url :
        new String[] {
          "http://169.254.169.254/latest/meta-data",
          "https://example.com",
          "http://user@localhost:1234/hook"
        })
      assertThrows(
          Rejected.class,
          () -> store.provision("atlas-card", new Provision(UUID.randomUUID(), KEY, SECRET, url)));
    assertEquals("Account[REDACTED]", account.toString());
  }

  @Test
  void oneWriterLockAndInvalidSnapshotsFailClosedWithoutResettingOperations() throws Exception {
    assertThrows(
        IllegalStateException.class,
        () -> new MockStore(directory.resolve("state.json"), "http://127.0.0.1:18090"));
    var account = accounts.get("atlas-card");
    store.submit(account, request("SALE", null, "100", "CARD", Scenario.SUCCESS), NOW);
    store.close();
    store = null;
    Files.writeString(directory.resolve("state.json"), "invalid snapshot");
    assertThrows(
        IllegalStateException.class,
        () -> new MockStore(directory.resolve("state.json"), "http://127.0.0.1:18090"));
    assertEquals("invalid snapshot", Files.readString(directory.resolve("state.json")));
  }

  private Request request(
      String kind, String original, String amount, String method, Scenario scenario) {
    return new Request(
        UUID.randomUUID(),
        kind,
        original,
        amount,
        "USD",
        method,
        Map.of("bindingId", "merchant-A"),
        scenario);
  }

  @Test
  void statusCanLagAnAlreadyAcceptedSuccessAcrossRestart() throws Exception {
    var account = accounts.get("atlas-card");
    var accepted =
        store
            .submit(account, request("SALE", null, "100", "CARD", Scenario.STATUS_LAG), NOW)
            .reply();
    assertEquals("PENDING", accepted.outcome());
    assertEquals("PENDING", store.status(account, accepted.operationId(), NOW).outcome());
    store.close();
    store = new MockStore(directory.resolve("state.json"), "http://127.0.0.1:18090");
    assertEquals("PENDING", store.status(account, accepted.operationId(), NOW).outcome());
    assertEquals("CONFIRMED_SUCCESS", store.status(account, accepted.operationId(), NOW).outcome());
    assertEquals(1, store.operations(account, NOW).size());
  }

  @Test
  void longPendingDoesNotTurnIntoSuccessOrReleaseRefundQuotaOnAClockDeadline() {
    var account = accounts.get("atlas-card");
    var sale =
        store.submit(account, request("SALE", null, "100", "CARD", Scenario.SUCCESS), NOW).reply();
    var held =
        store
            .submit(
                account,
                request("REFUND", sale.reference(), "60", "CARD", Scenario.PENDING_MANUAL),
                NOW)
            .reply();
    store.advance(NOW + 86400000);
    assertEquals("PENDING", store.status(account, held.operationId(), NOW).outcome());
    assertThrows(
        Rejected.class,
        () ->
            store.submit(
                account,
                request("REFUND", sale.reference(), "60", "CARD", Scenario.SUCCESS),
                NOW + 86400000));
  }

  @Test
  void repeatedSenderCrashesCannotBypassThePersistedDeliveryAttemptBudget() {
    var account = accounts.get("atlas-card");
    store.submit(account, request("SALE", null, "100", "CARD", Scenario.SUCCESS), NOW);
    for (int i = 0; i < 12; i++) assertNotNull(store.claimDelivery(NOW + i * 15000));
    assertNull(store.claimDelivery(NOW + 12 * 15000));
    assertEquals(true, store.deliveries(account).getFirst().get("dead"));
    assertEquals(12, store.deliveries(account).getFirst().get("attempts"));
  }

  @Test
  void credentialRotationInvalidatesAnAlreadyAuthenticatedRequestBeforeMutation() {
    var old = accounts.get("atlas-card");
    store.provision(
        "atlas-card",
        new Provision(old.id(), "rotated-local-api-key-123456", SECRET, old.webhookUrl()));
    assertThrows(Rejected.class, () -> store.authenticate("atlas-card", old.id(), KEY));
    assertThrows(
        Rejected.class,
        () -> store.submit(old, request("SALE", null, "100", "CARD", Scenario.SUCCESS), NOW));
    var current = store.authenticate("atlas-card", old.id(), "rotated-local-api-key-123456");
    assertTrue(store.operations(current, NOW).isEmpty());
    assertEquals(
        "CONFIRMED_SUCCESS",
        store
            .submit(current, request("SALE", null, "100", "CARD", Scenario.SUCCESS), NOW)
            .reply()
            .outcome());
  }
}
