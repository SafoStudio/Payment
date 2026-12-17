package com.safostudio.mockpsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.safostudio.mockpsp.Contracts.Provision;
import com.safostudio.mockpsp.Contracts.Request;
import com.safostudio.mockpsp.Contracts.Scenario;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class TreasuryStoreTest {
  @TempDir Path directory;
  static final String KEY = "treasury-store-key-123456789";
  static final String SECRET = "treasury-store-webhook-secret-1234567890";
  static final long NOW = 1700000000000L;

  @Test
  void allFourProvidersPersistBankPayoutAndReportAcrossRestart() throws Exception {
    for (var provider : Contracts.Provider.values()) {
      var file = directory.resolve(provider.key + ".json");
      var accountId = UUID.randomUUID();
      var operation = UUID.randomUUID();
      var report = UUID.randomUUID();
      try (var store = new MockStore(file, "http://127.0.0.1:18090")) {
        store.provision(
            provider.key, new Provision(accountId, KEY, SECRET, "http://127.0.0.1:18091/webhook"));
        var account = store.authenticate(provider.key, accountId, KEY);
        store.submit(
            account,
            new Request(
                UUID.randomUUID(),
                "SALE",
                null,
                "100",
                "USD",
                provider.methods.iterator().next(),
                Map.of(),
                Scenario.SUCCESS),
            NOW);
        var payout =
            new Request(
                operation,
                "PAYOUT",
                null,
                "60",
                "USD",
                "BANK_TRANSFER",
                Map.of("beneficiaryReference", "mock-bank:merchant"),
                Scenario.SUCCESS);
        store.submit(account, payout, NOW + 1);
        store.submit(account, payout, NOW + 1);
        assertEquals(2, store.operations(account, NOW).size());
        assertEquals(1, store.deliveries(account).size());
        assertEquals(2, store.report(account, 0, NOW + 100, report, 0, 1).total());
        // A later operation cannot alter the sealed report snapshot.
        store.submit(
            account,
            new Request(
                UUID.randomUUID(),
                "SALE",
                null,
                "10",
                "USD",
                provider.methods.iterator().next(),
                Map.of(),
                Scenario.SUCCESS),
            NOW + 2);
      }
      try (var store = new MockStore(file, "http://127.0.0.1:18090")) {
        var account = store.authenticate(provider.key, accountId, KEY);
        assertEquals("CONFIRMED_SUCCESS", store.status(account, operation, NOW).outcome());
        assertEquals(2, store.report(account, 0, NOW + 100, report, 1, 1).total());
      }
    }
  }

  @Test
  void retiresPreviouslyQueuedPayoutCallbacksAndRejectsManualReplay() throws Exception {
    var file = directory.resolve("old-payout.json");
    var accountId = UUID.randomUUID();
    try (var store = new MockStore(file, "http://127.0.0.1:18090")) {
      store.provision(
          "atlas-card", new Provision(accountId, KEY, SECRET, "http://127.0.0.1:18091/webhook"));
    }
    var json = new ObjectMapper();
    var snapshot = json.readValue(Files.readAllBytes(file), MockStore.State.class);
    var payoutEvent =
        new Contracts.Event(
            UUID.randomUUID().toString(),
            accountId,
            "atlas-card",
            UUID.randomUUID(),
            "PAYOUT",
            "atlas-card-payout-fixture",
            "CONFIRMED_SUCCESS",
            null,
            "10.00",
            "USD");
    var payout =
        new Contracts.Delivery(
            UUID.randomUUID(),
            accountId,
            json.writeValueAsString(payoutEvent),
            1,
            NOW,
            false,
            false);
    Files.write(
        file,
        json.writeValueAsBytes(
            new MockStore.State(
                snapshot.accounts(), snapshot.operations(), Map.of(payout.id(), payout))));

    try (var store = new MockStore(file, "http://127.0.0.1:18090")) {
      var account = store.authenticate("atlas-card", accountId, KEY);
      assertNull(store.claimDelivery(NOW));
      assertEquals(true, store.deliveries(account).getFirst().get("dead"));
      assertEquals(
          "PAYOUT_QUERY_ONLY",
          assertThrows(Contracts.Rejected.class, () -> store.redeliver(account, payout.id(), NOW))
              .code);
    }
  }

  @Test
  void payoutRequiresLiquidityInItsOwnCurrency() throws Exception {
    try (var store = new MockStore(directory.resolve("currency.json"), "http://127.0.0.1:18090")) {
      var id = UUID.randomUUID();
      store.provision("atlas-card", new Provision(id, KEY, SECRET, null));
      var account = store.authenticate("atlas-card", id, KEY);
      store.submit(
          account,
          new Request(UUID.randomUUID(), "SALE", null, "100", "USD", "CARD", Map.of(), Scenario.SUCCESS),
          NOW);
      var payout =
          new Request(
              UUID.randomUUID(), "PAYOUT", null, "10", "EUR", "BANK_TRANSFER",
              Map.of("beneficiaryReference", "mock-bank:merchant"), Scenario.SUCCESS);
      assertEquals(
          "INSUFFICIENT_PROVIDER_LIQUIDITY",
          assertThrows(Contracts.Rejected.class, () -> store.submit(account, payout, NOW)).code);
      store.submit(
          account,
          new Request(UUID.randomUUID(), "SALE", null, "10", "EUR", "CARD", Map.of(), Scenario.SUCCESS),
          NOW);
      assertEquals("CONFIRMED_SUCCESS", store.submit(account, payout, NOW).reply().outcome());
    }
  }

  @Test
  void payoutNeedsValidBeneficiaryAndRealSourceLiquidity() throws Exception {
    try (var store = new MockStore(directory.resolve("liquidity.json"), "http://127.0.0.1:18090")) {
      var id = UUID.randomUUID();
      store.provision("atlas-card", new Provision(id, KEY, SECRET, null));
      var account = store.authenticate("atlas-card", id, KEY);
      assertThrows(
          Contracts.Rejected.class,
          () ->
              store.submit(
                  account,
                  new Request(
                      UUID.randomUUID(),
                      "PAYOUT",
                      null,
                      "1",
                      "USD",
                      "BANK_TRANSFER",
                      Map.of(),
                      Scenario.SUCCESS),
                  NOW));
      assertThrows(
          Contracts.Rejected.class,
          () ->
              store.submit(
                  account,
                  new Request(
                      UUID.randomUUID(),
                      "PAYOUT",
                      null,
                      "1",
                      "USD",
                      "BANK_TRANSFER",
                      Map.of("beneficiaryReference", "mock-bank:merchant"),
                      Scenario.SUCCESS),
                  NOW));
    }
  }

  @Test
  void pendingPayoutConsumesCapacityAndConflictingKeyCannotChangeBeneficiary() throws Exception {
    try (var store = new MockStore(directory.resolve("pending.json"), "http://127.0.0.1:18090")) {
      var id = UUID.randomUUID();
      store.provision("atlas-card", new Provision(id, KEY, SECRET, null));
      var account = store.authenticate("atlas-card", id, KEY);
      store.submit(
          account,
          new Request(
              UUID.randomUUID(), "SALE", null, "100", "USD", "CARD", Map.of(), Scenario.SUCCESS),
          NOW);
      var operation = UUID.randomUUID();
      store.submit(
          account,
          new Request(
              operation,
              "PAYOUT",
              null,
              "80",
              "USD",
              "BANK_TRANSFER",
              Map.of("beneficiaryReference", "mock-bank:merchant"),
              Scenario.PENDING_MANUAL),
          NOW);
      assertThrows(
          Contracts.Rejected.class,
          () ->
              store.submit(
                  account,
                  new Request(
                      UUID.randomUUID(),
                      "PAYOUT",
                      null,
                      "30",
                      "USD",
                      "BANK_TRANSFER",
                      Map.of("beneficiaryReference", "mock-bank:merchant"),
                      Scenario.SUCCESS),
                  NOW));
      assertThrows(
          Contracts.Rejected.class,
          () ->
              store.submit(
                  account,
                  new Request(
                      operation,
                      "PAYOUT",
                      null,
                      "80",
                      "USD",
                      "BANK_TRANSFER",
                      Map.of("beneficiaryReference", "mock-bank:changed"),
                      Scenario.PENDING_MANUAL),
                  NOW));
    }
  }

  @Test
  void reportIdCannotBeReusedForAnotherAccountOrPeriod() throws Exception {
    try (var store = new MockStore(directory.resolve("scope.json"), "http://127.0.0.1:18090")) {
      var a = UUID.randomUUID();
      var b = UUID.randomUUID();
      store.provision("atlas-card", new Provision(a, KEY, SECRET, null));
      store.provision("atlas-card", new Provision(b, KEY, SECRET, null));
      var account = store.authenticate("atlas-card", a, KEY);
      var other = store.authenticate("atlas-card", b, KEY);
      var report = UUID.randomUUID();
      store.report(account, 0, NOW, report, 0, 200);
      assertThrows(Contracts.Rejected.class, () -> store.report(other, 0, NOW, report, 0, 200));
      assertThrows(
          Contracts.Rejected.class, () -> store.report(account, 0, NOW + 1, report, 0, 200));
      assertThrows(Contracts.Rejected.class, () -> store.report(account, 0, NOW, report, 0, 501));
    }
  }
}
