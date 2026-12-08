package com.safostudio.payment.merchant.webhook;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class WebhookSignatures {
  private static final SecureRandom RANDOM = new SecureRandom();

  private WebhookSignatures() {}

  public static String secret() {
    var bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /** HMAC over ASCII epoch seconds, '.', and the exact stored UTF-8 body. */
  public static String sign(String secret, long timestamp, byte[] body) {
    try {
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));
      return "v1=" + HexFormat.of().formatHex(mac.doFinal(body));
    } catch (java.security.GeneralSecurityException impossible) {
      throw new IllegalStateException("HMAC unavailable");
    }
  }

  public static boolean verify(
      String secret, long timestamp, byte[] body, String signature, Instant now) {
    if (timestamp < now.getEpochSecond() - 300
        || timestamp > now.getEpochSecond() + 300
        || signature == null
        || !signature.matches("v1=[0-9a-f]{64}")) return false;
    return MessageDigest.isEqual(
        sign(secret, timestamp, body).getBytes(StandardCharsets.US_ASCII),
        signature.getBytes(StandardCharsets.US_ASCII));
  }

  public static String aad(
      java.util.UUID organization, String environment, java.util.UUID endpoint, int version) {
    return "merchant-webhook:" + organization + ":" + environment + ":" + endpoint + ":" + version;
  }
}
