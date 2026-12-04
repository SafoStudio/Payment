package com.safostudio.payment.provider.adapter.mock;

import com.safostudio.payment.provider.adapter.ProviderResult;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Shared scenario parsing for mock adapters. Config contract:
 * {"behavior":"SUCCESS|DECLINE|TIMEOUT|MALFORMED|PENDING|CUSTOMER_ACTION|TRANSIENT"}. Absent or
 * empty config uses SUCCESS. TIMEOUT models acceptance with a lost response.
 */
final class MockScenario {

  enum Behavior {
    SUCCESS,
    DECLINE,
    TIMEOUT,
    MALFORMED,
    PENDING,
    CUSTOMER_ACTION,
    TRANSIENT
  }

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private MockScenario() {}

  static Behavior parse(String config) {
    if (config == null || config.isBlank()) {
      return Behavior.SUCCESS;
    }
    try {
      JsonNode node = MAPPER.readTree(config);
      if (node == null || !node.isObject()) {
        return Behavior.MALFORMED;
      }
      JsonNode behavior = node.get("behavior");
      if (behavior == null || behavior.isNull()) {
        return Behavior.SUCCESS;
      }
      return Behavior.valueOf(behavior.asString());
    } catch (RuntimeException ex) {
      return Behavior.MALFORMED;
    }
  }

  static ProviderResult apply(
      String adapterKey, String operation, UUID operationId, Behavior behavior) {
    return switch (behavior) {
      case SUCCESS -> ProviderResult.succeeded(adapterKey + "-" + operation + "-" + operationId);
      case DECLINE ->
          new ProviderResult(ProviderResult.Outcome.FINAL_DECLINE, null, "MOCK_DECLINED");
      case TIMEOUT -> ProviderResult.unknown("MOCK_TIMEOUT");
      case MALFORMED ->
          new ProviderResult(ProviderResult.Outcome.CONFIGURATION_ERROR, null, "MALFORMED_CONFIG");
      case PENDING -> new ProviderResult(ProviderResult.Outcome.PENDING, null, null);
      case CUSTOMER_ACTION ->
          new ProviderResult(ProviderResult.Outcome.CUSTOMER_ACTION, null, null);
      case TRANSIENT -> ProviderResult.notSubmitted("MOCK_NOT_SUBMITTED");
    };
  }
}
