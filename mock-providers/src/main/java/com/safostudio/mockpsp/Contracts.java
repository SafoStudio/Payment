package com.safostudio.mockpsp;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Own demo protocol, deliberately independent of the hub's Java classes and database. */
public final class Contracts {
  private Contracts() {}

  public enum Provider {
    ATLAS_CARD("atlas-card", "Atlas Cards", Set.of("CARD")),
    RIVER_BANK("river-bank", "River Bank", Set.of("BANK_TRANSFER")),
    ORBIT_WALLET("orbit-wallet", "Orbit Wallet", Set.of("WALLET")),
    SUMMIT_PAY("summit-pay", "Summit Pay", Set.of("CARD", "BANK_TRANSFER", "WALLET"));

    public final String key;
    public final String label;
    public final Set<String> methods;

    Provider(String key, String label, Set<String> methods) {
      this.key = key;
      this.label = label;
      this.methods = methods;
    }

    public static Provider find(String key) {
      for (var provider : values()) if (provider.key.equals(key)) return provider;
      throw new Rejected(404, "UNKNOWN_PROVIDER");
    }
  }

  public enum Scenario {
    SUCCESS,
    DECLINE,
    PENDING,
    CUSTOMER_ACTION,
    TIMEOUT_AFTER_ACCEPT,
    LOST_CALLBACK,
    DUPLICATE_CALLBACK,
    DUPLICATE_CALLBACK_NEW_EVENT_ID,
    OUT_OF_ORDER,
    TRANSIENT_BEFORE_ACCEPT,
    RATE_LIMIT,
    PENDING_MANUAL,
    STATUS_LAG,
    FENCED_NON_EXECUTION
  }

  public record Provision(UUID accountId, String apiKey, String webhookSecret, String webhookUrl) {
    @Override
    public String toString() {
      return "Provision[REDACTED]";
    }
  }

  public record Account(
      UUID id, String provider, String apiKeyHash, String webhookSecret, String webhookUrl) {
    @Override
    public String toString() {
      return "Account[REDACTED]";
    }
  }

  public record Request(
      UUID operationId,
      String kind,
      String originalReference,
      String amount,
      String currency,
      String method,
      Map<String, String> metadata,
      Scenario scenario) {
    public Request {
      if (operationId == null
          || !Set.of("SALE", "REFUND", "PAYOUT").contains(kind == null ? "" : kind))
        throw new Rejected(400, "INVALID_OPERATION");
      try {
        var money = new BigDecimal(amount);
        if (money.signum() <= 0
            || money.stripTrailingZeros().scale() > 2
            || money.compareTo(new BigDecimal("1000000000000")) > 0)
          throw new IllegalArgumentException();
        amount = money.stripTrailingZeros().toPlainString();
      } catch (RuntimeException invalid) {
        throw new Rejected(400, "INVALID_AMOUNT");
      }
      if (!Set.of("USD", "EUR").contains(currency == null ? "" : currency))
        throw new Rejected(400, "UNSUPPORTED_CURRENCY");
      metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
      if (metadata.size() > 8
          || metadata.entrySet().stream()
              .anyMatch(e -> e.getKey().length() > 80 || e.getValue().length() > 255))
        throw new Rejected(400, "INVALID_METADATA");
      if (originalReference != null
          && (originalReference.isBlank() || originalReference.length() > 255))
        throw new Rejected(400, "INVALID_ORIGINAL_REFERENCE");
      scenario = scenario == null ? Scenario.SUCCESS : scenario;
    }
  }

  public record Operation(
      UUID accountId,
      Request request,
      String reference,
      String outcome,
      String code,
      UUID checkoutToken,
      long createdAt,
      long completeAt,
      int staleReadsRemaining) {}

  public record Delivery(
      UUID id,
      UUID accountId,
      String body,
      int attempts,
      long nextAttemptAt,
      boolean delivered,
      boolean dead) {}

  public record Reply(
      UUID operationId,
      String reference,
      String outcome,
      String code,
      String amount,
      String currency,
      String kind,
      String actionUrl) {}

  public record Submission(Reply reply, boolean lostResponse, boolean transientFailure) {}

  public record ReportLine(
      UUID operationId,
      String kind,
      String reference,
      String outcome,
      String amount,
      String currency,
      String fee,
      String net,
      long occurredAt) {}

  public record Report(
      UUID id, UUID accountId, long from, long until, java.util.List<ReportLine> lines) {}

  public record ReportPage(
      UUID reportId,
      UUID accountId,
      long from,
      long until,
      int total,
      int offset,
      java.util.List<ReportLine> lines) {}

  public record Event(
      String eventId,
      UUID accountId,
      String provider,
      UUID operationId,
      String kind,
      String reference,
      String outcome,
      String code,
      String amount,
      String currency) {}

  public static final class Rejected extends RuntimeException {
    public final int status;
    public final String code;

    public Rejected(int status, String code) {
      super(code);
      this.status = status;
      this.code = code;
    }
  }
}
