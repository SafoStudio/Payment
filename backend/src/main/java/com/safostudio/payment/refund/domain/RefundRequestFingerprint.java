package com.safostudio.payment.refund.domain;

import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/** Canonical refund command, scoped independently from payment:create and its response TTL. */
public final class RefundRequestFingerprint {
  private RefundRequestFingerprint() {}

  public static String compute(
      UUID organization, Environment environment, RefundRequestCommand command) {
    Objects.requireNonNull(organization);
    Objects.requireNonNull(environment);
    Objects.requireNonNull(command);
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var field :
          new String[] {
            "refund:request:v1",
            organization.toString(),
            environment.name(),
            command.paymentId().toString(),
            command.amount().currency(),
            command.amount().decimal(),
            command.reason()
          }) {
        var bytes = field.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }
}
