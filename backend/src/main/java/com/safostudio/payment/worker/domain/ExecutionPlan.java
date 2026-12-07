package com.safostudio.payment.worker.domain;

import com.safostudio.payment.provider.adapter.ProviderRequest;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.NonNull;
import tools.jackson.databind.ObjectMapper;

/**
 * Trusted persisted operation snapshot; original charge and current operation references differ.
 */
public record ExecutionPlan(
    Action action,
    UUID operationId,
    UUID paymentId,
    UUID attemptId,
    UUID providerOperationId,
    UUID accountId,
    String adapter,
    long attemptVersion,
    String reference,
    Money amount,
    String method,
    int httpTimeoutMs,
    ProviderRequest.Operation operationKind,
    String originalPaymentReference,
    Map<String, String> bindingMetadata) {
  private static final ObjectMapper JSON = new ObjectMapper();

  public enum Action {
    SUBMIT,
    QUERY,
    WAIT,
    ACCOUNTING,
    ACK
  }

  public ExecutionPlan {
    bindingMetadata = Map.copyOf(bindingMetadata);
  }

  public static ExecutionPlan decode(String value) {
    var n = JSON.readTree(value);
    var metadata = new HashMap<String, String>();
    for (var key :
        new String[] {
          "bindingId", "externalMerchantRef", "externalAccountHolderRef", "externalBalanceRef"
        }) {
      var field = n.get("bindingMetadata").get(key);
      if (field != null && !field.isNull()) metadata.put(key, field.asString());
    }
    return new ExecutionPlan(
        Action.valueOf(n.get("action").asString()),
        UUID.fromString(n.get("operationId").asString()),
        UUID.fromString(n.get("paymentId").asString()),
        UUID.fromString(n.get("attemptId").asString()),
        UUID.fromString(n.get("providerOperationId").asString()),
        UUID.fromString(n.get("accountId").asString()),
        n.get("adapter").asString(),
        n.get("attemptVersion").asLong(),
        n.get("reference").isNull() ? null : n.get("reference").asString(),
        Money.parse(n.get("amount").asString(), n.get("currency").asString()),
        n.get("method").asString(),
        n.get("httpTimeoutMs").asInt(),
        ProviderRequest.Operation.valueOf(n.get("operationKind").asString()),
        n.get("originalPaymentReference").isNull()
            ? null
            : n.get("originalPaymentReference").asString(),
        metadata);
  }

  public ProviderRequest request(Environment environment) {
    return new ProviderRequest(
        environment,
        paymentId,
        providerOperationId,
        operationKind,
        originalPaymentReference,
        reference,
        amount.amount(),
        amount.currency(),
        method,
        null,
        bindingMetadata,
        Map.of());
  }

  @Override
  public @NonNull String toString() {
    return "ExecutionPlan[action=" + action + ", attemptId=" + attemptId + ", details=REDACTED]";
  }
}
