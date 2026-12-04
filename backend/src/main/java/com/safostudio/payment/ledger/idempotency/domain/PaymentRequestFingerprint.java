package com.safostudio.payment.ledger.idempotency.domain;

import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/** Versioned canonical payment:create request, independent of JSON order and decimal spelling. */
public final class PaymentRequestFingerprint {
  private PaymentRequestFingerprint() {}

  public static String compute(
      UUID organizationId,
      Environment environment,
      UUID bindingId,
      Money amount,
      String method,
      String merchantReference) {
    Objects.requireNonNull(organizationId);
    Objects.requireNonNull(environment);
    Objects.requireNonNull(bindingId);
    Objects.requireNonNull(amount).positive();
    if (method == null || !method.matches("[A-Z][A-Z0-9_]{0,39}"))
      throw new IllegalArgumentException("Canonical method required");
    if (merchantReference != null
        && (merchantReference.isBlank() || merchantReference.length() > 200))
      throw new IllegalArgumentException("Invalid merchant reference");
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (String field :
          new String[] {
            "payment:create:v1",
            organizationId.toString(),
            environment.name(),
            bindingId.toString(),
            amount.currency(),
            amount.decimal(),
            method,
            merchantReference
          }) {
        // Length framing distinguishes absent fields and prevents delimiter injection collisions.
        byte[] bytes = field == null ? new byte[0] : field.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(field == null ? -1 : bytes.length).array());
        digest.update(bytes);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }
}
