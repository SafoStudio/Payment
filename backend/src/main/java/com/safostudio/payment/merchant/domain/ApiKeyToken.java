package com.safostudio.payment.merchant.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import org.jspecify.annotations.NonNull;

/** Public identifier plus 256 random secret bits. Neither hash nor secret belongs in logs. */
public record ApiKeyToken(UUID id, String prefix, String secret, String hash) {
  private static final SecureRandom RANDOM = new SecureRandom();

  public static ApiKeyToken generate() {
    UUID id = UUID.randomUUID();
    String prefix = "psh_sbx_" + id.toString().replace("-", "");
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    String secret = prefix + "_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    return new ApiKeyToken(id, prefix, secret, digest(secret));
  }

  public static ApiKeyToken parse(String value) {
    if (value == null || !value.matches("psh_sbx_[0-9a-f]{32}_[A-Za-z0-9_-]{43}"))
      throw new IllegalArgumentException("Invalid merchant credential");
    String hex = value.substring(8, 40);
    UUID id =
        UUID.fromString(
            hex.substring(0, 8)
                + "-"
                + hex.substring(8, 12)
                + "-"
                + hex.substring(12, 16)
                + "-"
                + hex.substring(16, 20)
                + "-"
                + hex.substring(20));
    return new ApiKeyToken(id, value.substring(0, 40), value, digest(value));
  }

  private static String digest(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable");
    }
  }

  @Override
  public @NonNull String toString() {
    return "ApiKeyToken[REDACTED]";
  }
}
