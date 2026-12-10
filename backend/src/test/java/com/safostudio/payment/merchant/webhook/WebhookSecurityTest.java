package com.safostudio.payment.merchant.webhook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class WebhookSecurityTest {
  @Test
  void signaturesBindExactUnicodeBytesAndTimestampAndRejectOldOrFutureReplays() {
    // Independently generated using Node crypto's HMAC over ASCII timestamp-dot and raw UTF-8.
    assertEquals(
        "v1=3ef2a48b505b22319622c54cc8c7d7befee9f83a36418c49f7eee17b974da02f",
        WebhookSignatures.sign(
            "A".repeat(43),
            1700000000L,
            "{\"id\":\"fixture\",\"amount\":\"10.00\",\"note\":\"Возврат €\"}"
                .getBytes(StandardCharsets.UTF_8)));
    String secret = WebhookSignatures.secret();
    long timestamp = Instant.now().getEpochSecond();
    byte[] body = "{\"message\":\"Возврат 10.00 €\"}".getBytes(StandardCharsets.UTF_8);
    var signature = WebhookSignatures.sign(secret, timestamp, body);
    assertTrue(
        WebhookSignatures.verify(
            secret, timestamp, body, signature, Instant.ofEpochSecond(timestamp)));
    assertFalse(
        WebhookSignatures.verify(
            secret,
            timestamp,
            (new String(body, StandardCharsets.UTF_8) + " ").getBytes(StandardCharsets.UTF_8),
            signature,
            Instant.ofEpochSecond(timestamp)));
    assertFalse(
        WebhookSignatures.verify(
            secret, timestamp + 1, body, signature, Instant.ofEpochSecond(timestamp)));
    assertFalse(
        WebhookSignatures.verify(
            WebhookSignatures.secret(),
            timestamp,
            body,
            signature,
            Instant.ofEpochSecond(timestamp)));
    assertFalse(
        WebhookSignatures.verify(
            secret, timestamp, body, signature, Instant.ofEpochSecond(timestamp + 301)));
    assertFalse(
        WebhookSignatures.verify(
            secret, timestamp, body, signature, Instant.ofEpochSecond(timestamp - 301)));
  }

  @Test
  void rejectsPrivateSpecialTranslatedAndMetadataAddressesIncludingMixedDnsAnswers()
      throws Exception {
    for (var address :
        List.of(
            "0.0.0.0",
            "10.1.2.3",
            "100.64.0.1",
            "127.0.0.1",
            "169.254.169.254",
            "172.16.0.1",
            "192.168.1.1",
            "192.0.2.1",
            "198.18.0.1",
            "198.51.100.1",
            "203.0.113.1",
            "224.0.0.1",
            "255.255.255.255",
            "::",
            "::1",
            "fd00::1",
            "fe80::1",
            "2001:db8::1",
            "3fff::1",
            "3ffe::1",
            "2002:7f00:1::1",
            "64:ff9b::7f00:1",
            "::ffff:127.0.0.1"))
      assertFalse(WebhookDestinationPolicy.publicAddress(InetAddress.getByName(address)), address);
    var publicIp = InetAddress.getByName("8.8.8.8");
    assertTrue(WebhookDestinationPolicy.publicAddress(publicIp));
    assertTrue(
        WebhookDestinationPolicy.publicAddress(InetAddress.getByName("2606:4700:4700::1111")));
    try (var policy =
        new WebhookDestinationPolicy(
            "", host -> new InetAddress[] {publicIp, InetAddress.getLoopbackAddress()})) {
      assertThrows(
          WebhookDestinationPolicy.Blocked.class,
          () -> policy.resolve("https://merchant.example/events", Environment.SANDBOX));
    }
  }

  @Test
  void validatesEveryAttemptAgainToBlockDnsRebindingAndRejectsCredentialAndRedirectTargets()
      throws Exception {
    var calls = new AtomicInteger();
    var publicIp = InetAddress.getByName("8.8.8.8");
    try (var policy =
        new WebhookDestinationPolicy(
            "",
            host ->
                new InetAddress[] {
                  calls.getAndIncrement() == 0 ? publicIp : InetAddress.getLoopbackAddress()
                })) {
      assertEquals(
          publicIp,
          policy
              .resolve("https://merchant.example/events", Environment.SANDBOX)
              .addresses()
              .getFirst());
      assertThrows(
          WebhookDestinationPolicy.Blocked.class,
          () -> policy.resolve("https://merchant.example/events", Environment.SANDBOX));
    }
    try (var policy = new WebhookDestinationPolicy("", host -> new InetAddress[] {publicIp})) {
      for (var url :
          List.of(
              "http://merchant.example/events",
              "https://merchant.example:8443/events",
              "https://user:secret@merchant.example/events",
              "https://merchant.example/events?token=secret",
              "https://merchant.example/events#fragment",
              "https://merchant.example./events",
              "file:///etc/passwd",
              "https://merchant.example/\r\nX-Evil:x"))
        assertThrows(
            WebhookDestinationPolicy.Blocked.class,
            () -> policy.resolve(url, Environment.SANDBOX),
            url);
    }
  }

  @Test
  void loopbackRequiresExactOperatorOriginAndSandboxAndTransportDoesNotFollowRedirects()
      throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var received = new AtomicInteger();
    var captured = new AtomicReference<com.sun.net.httpserver.Headers>();
    var payload = new AtomicReference<byte[]>();
    server.createContext(
        "/events",
        exchange -> {
          received.incrementAndGet();
          captured.set(exchange.getRequestHeaders());
          payload.set(exchange.getRequestBody().readAllBytes());
          exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data");
          exchange.sendResponseHeaders(302, -1);
          exchange.close();
        });
    server.start();
    String origin = "http://127.0.0.1:" + server.getAddress().getPort();
    String secret = WebhookSignatures.secret();
    var event = UUID.randomUUID();
    var delivery = UUID.randomUUID();
    var endpoint = UUID.randomUUID();
    try (var policy = new WebhookDestinationPolicy(origin)) {
      assertThrows(
          WebhookDestinationPolicy.Blocked.class,
          () -> policy.resolve(origin + "/events", Environment.LIVE));
      assertThrows(
          WebhookDestinationPolicy.Blocked.class,
          () ->
              policy.resolve(
                  origin.replace("127.0.0.1", "localhost") + "/events", Environment.SANDBOX));
      var result =
          new WebhookTransport(policy)
              .send(
                  new WebhookTransport.Delivery(
                      origin + "/events",
                      Environment.SANDBOX,
                      event,
                      delivery,
                      endpoint,
                      2,
                      secret,
                      "{\"id\":\"" + event + "\"}"));
      assertEquals("REDIRECT_BLOCKED", result.error());
      assertEquals(302, result.status());
      assertEquals(1, received.get());
      assertEquals(event.toString(), captured.get().getFirst("Webhook-Id"));
      assertEquals(endpoint.toString(), captured.get().getFirst("Webhook-Endpoint-Id"));
      assertEquals(delivery.toString(), captured.get().getFirst("Webhook-Delivery-Id"));
      assertEquals("2", captured.get().getFirst("Webhook-Key-Id"));
      assertTrue(
          WebhookSignatures.verify(
              secret,
              Long.parseLong(captured.get().getFirst("Webhook-Timestamp")),
              payload.get(),
              captured.get().getFirst("Webhook-Signature"),
              Instant.now()));
    } finally {
      server.stop(0);
    }
    try (var strict = new WebhookDestinationPolicy("")) {
      assertThrows(
          WebhookDestinationPolicy.Blocked.class,
          () -> strict.resolve(origin + "/events", Environment.SANDBOX));
    }
  }
}
