package com.safostudio.payment.provider.service;

import com.safostudio.payment.provider.domain.ProviderEvent;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.NonNull;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Bounded original-byte intake. Explicit construction only; no public HTTP route is enabled. */
public final class ProviderWebhookIntake {
  /**
   * A provider implementation must authenticate the original bytes before trusting parsed fields,
   * check its documented replay rules, and resolve the root account from trusted configuration.
   * Header lists retain duplicates so that signature verification can reject ambiguous input. Never
   * use an organization/account ID from the body as the authority for account resolution.
   */
  @FunctionalInterface
  public interface Verifier {
    VerifiedDelivery verify(byte[] originalBytes, Map<String, List<String>> headers);
  }

  public record VerifiedDelivery(UUID trustedAccount, ProviderEvent event) {
    public VerifiedDelivery {
      Objects.requireNonNull(trustedAccount);
      Objects.requireNonNull(event);
    }

    @Override
    public @NonNull String toString() {
      return "VerifiedDelivery[REDACTED]";
    }
  }

  public record VerifiedPayload(VerifiedDelivery delivery, String hash) {
    @Override
    public @NonNull String toString() {
      return "VerifiedPayload[REDACTED]";
    }
  }

  private final ProviderInbox inbox;
  private final Verifier verifier;
  private final int maxBodyBytes;

  public ProviderWebhookIntake(ProviderInbox inbox, Verifier verifier, int maxBodyBytes) {
    this.inbox = Objects.requireNonNull(inbox);
    this.verifier = Objects.requireNonNull(verifier);
    if (maxBodyBytes < 1 || maxBodyBytes > 1024 * 1024)
      throw new IllegalArgumentException("Invalid webhook body limit");
    this.maxBodyBytes = maxBodyBytes;
  }

  /**
   * The caller owns the stream. A receipt is returned only after verification and durable commit;
   * verification, read, or storage failures must not be acknowledged as a successful delivery.
   */
  public UUID receive(InputStream body, Map<String, List<String>> headers) throws IOException {
    var verified = verify(body, headers);
    return inbox.persistVerified(
        verified.delivery().trustedAccount(), verified.delivery().event(), verified.hash());
  }

  /** Authentication only; the caller must durably commit the verified payload before ACK. */
  public VerifiedPayload verify(InputStream body, Map<String, List<String>> headers)
      throws IOException {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Webhook verification cannot inherit a transaction");
    Objects.requireNonNull(body);
    var safeHeaders = boundedHeaders(headers);
    byte[] original = body.readNBytes(maxBodyBytes + 1);
    if (original.length > maxBodyBytes) throw new PayloadTooLarge();
    if (original.length == 0) throw new IllegalArgumentException("Invalid webhook body size");
    // A verifier/parser cannot change the original-byte fingerprint retained in the receipt.
    var delivery = Objects.requireNonNull(verifier.verify(original.clone(), safeHeaders));
    return new VerifiedPayload(delivery, sha256(original));
  }

  private static Map<String, List<String>> boundedHeaders(Map<String, List<String>> headers) {
    if (headers == null || headers.size() > 64)
      throw new IllegalArgumentException("Invalid webhook headers");
    var snapshot = new HashMap<String, List<String>>();
    long characters = 0;
    for (var entry : headers.entrySet()) {
      var name = entry.getKey();
      var values = entry.getValue();
      if (name == null
          || name.isBlank()
          || name.length() > 128
          || values == null
          || values.size() > 16) throw new IllegalArgumentException("Invalid webhook headers");
      characters += name.length();
      for (var value : values) {
        if (value == null || value.length() > 8192)
          throw new IllegalArgumentException("Invalid webhook headers");
        characters += value.length();
      }
      if (characters > 16384) throw new IllegalArgumentException("Webhook headers too large");
      snapshot.put(name, List.copyOf(values));
    }
    return Map.copyOf(snapshot);
  }

  private static String sha256(byte[] original) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable");
    }
  }

  public static final class PayloadTooLarge extends IllegalArgumentException {
    public PayloadTooLarge() {
      super("Webhook body too large");
    }
  }
}
