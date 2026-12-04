package com.safostudio.mockpsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.mockpsp.Contracts.Provision;
import com.safostudio.mockpsp.Contracts.Request;
import com.safostudio.mockpsp.Contracts.Scenario;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WebhookDeliveryTest {
  @TempDir Path directory;

  @Test
  void signedHttpDeliveryRetriesOriginalBytesWithFreshTimestampAfterRestart() throws Exception {
    String secret = "local-demo-signing-secret-12345678901234567890";
    UUID accountId = UUID.randomUUID();
    var calls = new AtomicInteger();
    var now = new AtomicLong(1700000000000L);
    List<String> bodies = new ArrayList<>();
    List<String> timestamps = new ArrayList<>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/hook",
        exchange -> {
          byte[] body = exchange.getRequestBody().readAllBytes();
          var headers = exchange.getRequestHeaders();
          try {
            String timestamp = headers.getFirst("X-Mock-Timestamp");
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(
                (timestamp + ".atlas-card." + accountId + ".").getBytes(StandardCharsets.UTF_8));
            assertEquals(
                "v1=" + HexFormat.of().formatHex(mac.doFinal(body)),
                headers.getFirst("X-Mock-Signature"));
            assertEquals(accountId.toString(), headers.getFirst("X-Mock-Account"));
            bodies.add(new String(body, StandardCharsets.UTF_8));
            timestamps.add(timestamp);
            exchange.sendResponseHeaders(calls.incrementAndGet() == 1 ? 503 : 202, -1);
          } catch (java.security.GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
          } finally {
            exchange.close();
          }
        });
    server.start();
    Path data = directory.resolve("state.json");
    try {
      try (var store = new MockStore(data, "http://127.0.0.1:18090")) {
        store.provision(
            "atlas-card",
            new Provision(
                accountId,
                "local-demo-api-key-123456",
                secret,
                "http://127.0.0.1:" + server.getAddress().getPort() + "/hook"));
        var account = store.authenticate("atlas-card", accountId, "local-demo-api-key-123456");
        store.submit(
            account,
            new Request(
                UUID.randomUUID(), "SALE", null, "100", "USD", "CARD", Map.of(), Scenario.SUCCESS),
            now.get());
        new WebhookDelivery(store, HttpClient.newHttpClient(), now::get).tick();
        assertEquals(1, calls.get());
        assertEquals(false, store.deliveries(account).getFirst().get("delivered"));
      }
      now.addAndGet(3000);
      try (var store = new MockStore(data, "http://127.0.0.1:18090")) {
        new WebhookDelivery(store, HttpClient.newHttpClient(), now::get).tick();
        var account = store.authenticate("atlas-card", accountId, "local-demo-api-key-123456");
        assertEquals(true, store.deliveries(account).getFirst().get("delivered"));
      }
      assertEquals(2, calls.get());
      assertEquals(bodies.getFirst(), bodies.getLast());
      assertNotEquals(timestamps.getFirst(), timestamps.getLast());
      assertTrue(bodies.getFirst().contains("CONFIRMED_SUCCESS"));
    } finally {
      server.stop(0);
    }
  }
}
