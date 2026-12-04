package com.safostudio.payment.provider.adapter.mock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.safostudio.payment.provider.adapter.ProviderRequest.Operation;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

class MockWebhookVerifierTest {
  final String secret = "local-demo-signing-secret-12345678901234567890";
  final UUID account = UUID.randomUUID();
  final UUID key = UUID.randomUUID();
  final long timestamp = 1700000000;
  final Clock clock = Clock.fixed(Instant.ofEpochSecond(timestamp), ZoneOffset.UTC);
  final byte[] body =
      ("{\"eventId\":\"event-1\",\"accountId\":\""
              + account
              + "\",\"provider\":\"atlas-card\",\"operationId\":\""
              + key
              + "\",\"kind\":\"SALE\",\"reference\":\"remote\",\"outcome\":\"CONFIRMED_SUCCESS\",\"code\":null}")
          .getBytes(StandardCharsets.UTF_8);

  @Test
  void originalByteSignatureProducesOnlyTheConfiguredAccountAndStableOperationKey()
      throws Exception {
    var verified = verifier().verify(body, headers(body, timestamp));
    assertEquals(account, verified.trustedAccount());
    assertEquals(key, verified.event().providerOperationId());
    assertEquals(Operation.SALE, verified.event().operation());
    assertEquals("VerifiedDelivery[REDACTED]", verified.toString());
  }

  @Test
  void byteTamperingExpiredTimestampFutureTimestampAndWrongAccountAreRejected() throws Exception {
    var headers = headers(body, timestamp);
    var changed = body.clone();
    changed[changed.length - 2] = ' ';
    assertThrows(AccessDeniedException.class, () -> verifier().verify(changed, headers));
    for (long time : new long[] {timestamp - 301, timestamp + 301}) {
      var expired = headers(body, time);
      assertThrows(AccessDeniedException.class, () -> verifier().verify(body, expired));
    }
    var wrong = new MockWebhookVerifier(UUID.randomUUID(), "atlas-card", secret, clock);
    assertThrows(AccessDeniedException.class, () -> wrong.verify(body, headers));
  }

  @Test
  void duplicateHeadersCaseVariantsWrongProviderAndBodyAccountConflictsAreRejected()
      throws Exception {
    var original = headers(body, timestamp);
    var duplicate = new HashMap<>(original);
    duplicate.put("x-mock-signature", original.get("X-Mock-Signature"));
    assertThrows(AccessDeniedException.class, () -> verifier().verify(body, duplicate));
    var multi = new HashMap<>(original);
    multi.put("X-Mock-Timestamp", List.of(Long.toString(timestamp), Long.toString(timestamp)));
    assertThrows(AccessDeniedException.class, () -> verifier().verify(body, multi));
    var wrongProvider = new MockWebhookVerifier(account, "summit-pay", secret, clock);
    assertThrows(AccessDeniedException.class, () -> wrongProvider.verify(body, original));
    byte[] wrongBody =
        new String(body, StandardCharsets.UTF_8)
            .replace(account.toString(), UUID.randomUUID().toString())
            .getBytes(StandardCharsets.UTF_8);
    var signed = headers(wrongBody, timestamp);
    assertThrows(AccessDeniedException.class, () -> verifier().verify(wrongBody, signed));
  }

  @Test
  void signedLocalTransportOutcomesCannotBecomeWebhookEvidence() throws Exception {
    for (String outcome :
        new String[] {"NOT_EXECUTED", "UNKNOWN", "TRANSIENT_FAILURE", "CONFIGURATION_ERROR"}) {
      byte[] invalid =
          new String(body, StandardCharsets.UTF_8)
              .replace("CONFIRMED_SUCCESS", outcome)
              .replace("\"code\":null", "\"code\":\"INVALID\"")
              .getBytes(StandardCharsets.UTF_8);
      var signed = headers(invalid, timestamp);
      assertThrows(AccessDeniedException.class, () -> verifier().verify(invalid, signed));
    }
  }

  private MockWebhookVerifier verifier() {
    return new MockWebhookVerifier(account, "atlas-card", secret, clock);
  }

  private Map<String, List<String>> headers(byte[] bytes, long time) throws Exception {
    var mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    mac.update((time + ".atlas-card." + account + ".").getBytes(StandardCharsets.UTF_8));
    return Map.of(
        "X-Mock-Timestamp",
        List.of(Long.toString(time)),
        "X-Mock-Provider",
        List.of("atlas-card"),
        "X-Mock-Account",
        List.of(account.toString()),
        "X-Mock-Signature",
        List.of("v1=" + HexFormat.of().formatHex(mac.doFinal(bytes))));
  }
}
