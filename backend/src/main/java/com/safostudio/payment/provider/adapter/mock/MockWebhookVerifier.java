package com.safostudio.payment.provider.adapter.mock;

import com.safostudio.payment.provider.adapter.ProviderRequest.Operation;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.domain.ProviderEvent;
import com.safostudio.payment.provider.service.ProviderWebhookIntake.VerifiedDelivery;
import com.safostudio.payment.provider.service.ProviderWebhookIntake.Verifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.ObjectMapper;

/** Verifies only our independent mock-providers protocol, never a real PSP signature. */
public final class MockWebhookVerifier implements Verifier {
  private final UUID account;
  private final String provider;
  private final byte[] secret;
  private final Clock clock;
  private final ObjectMapper json = new ObjectMapper();

  public MockWebhookVerifier(UUID trustedAccount, String provider, String secret, Clock clock) {
    if (!Set.of("atlas-card", "river-bank", "orbit-wallet", "summit-pay").contains(provider)
        || trustedAccount == null
        || secret == null
        || secret.length() < 32)
      throw new IllegalArgumentException("Invalid mock webhook verifier configuration");
    this.account = trustedAccount;
    this.provider = provider;
    this.secret = secret.getBytes(StandardCharsets.UTF_8);
    this.clock = clock;
  }

  @Override
  public VerifiedDelivery verify(byte[] originalBytes, Map<String, List<String>> headers) {
    try {
      String time = single(headers, "x-mock-timestamp");
      long timestamp = Long.parseLong(time);
      long now = clock.instant().getEpochSecond();
      if (!Long.toString(timestamp).equals(time)
          || timestamp < now - 300
          || timestamp > now + 300
          || !account.toString().equals(single(headers, "x-mock-account"))
          || !provider.equals(single(headers, "x-mock-provider")))
        throw new IllegalArgumentException();
      String signature = single(headers, "x-mock-signature");
      if (!signature.matches("v1=[0-9a-f]{64}")) throw new IllegalArgumentException();
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret, "HmacSHA256"));
      mac.update((time + "." + provider + "." + account + ".").getBytes(StandardCharsets.UTF_8));
      if (!MessageDigest.isEqual(
          mac.doFinal(originalBytes), HexFormat.of().parseHex(signature.substring(3))))
        throw new IllegalArgumentException();
      var event = json.readTree(originalBytes);
      if (!account.toString().equals(event.path("accountId").asString())
          || !provider.equals(event.path("provider").asString()))
        throw new IllegalArgumentException();
      var operation = Operation.valueOf(event.path("kind").asString());
      var outcome = ProviderResult.Outcome.valueOf(event.path("outcome").asString());
      var result =
          new ProviderResult(
              outcome, event.path("reference").asString(null), event.path("code").asString(null));
      return new VerifiedDelivery(
          account,
          new ProviderEvent(
              event.path("eventId").asString(),
              operation.name() + "_" + outcome.name(),
              result.providerReference(),
              UUID.fromString(event.path("operationId").asString()),
              operation,
              result));
    } catch (Exception invalid) {
      throw new AccessDeniedException("Invalid mock provider delivery");
    }
  }

  private static String single(Map<String, List<String>> headers, String name) {
    var values =
        headers.entrySet().stream()
            .filter(e -> e.getKey().toLowerCase(Locale.ROOT).equals(name))
            .flatMap(e -> e.getValue().stream())
            .toList();
    if (values.size() != 1) throw new IllegalArgumentException();
    return values.getFirst();
  }
}
