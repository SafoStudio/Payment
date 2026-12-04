package com.safostudio.payment.provider.adapter.mock;

import com.safostudio.payment.provider.adapter.ProviderAdapter;
import com.safostudio.payment.provider.adapter.ProviderRequest;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;

/** Calls the separate mock-providers process; never fabricates a provider result in the hub. */
public final class HttpMockProviderAdapter implements ProviderAdapter {
  private final String provider;
  private final Set<String> methods;
  private final URI base;
  private final HttpClient http;
  private final ObjectMapper json = new ObjectMapper();

  public HttpMockProviderAdapter(String provider, Set<String> methods, URI base, HttpClient http) {
    if (!Set.of("atlas-card", "river-bank", "orbit-wallet", "summit-pay").contains(provider))
      throw new IllegalArgumentException("Unknown mock provider");
    if (!"http".equals(base.getScheme())
        || base.getHost() == null
        || !Set.of("127.0.0.1", "localhost", "[::1]", "::1").contains(base.getHost())
        || base.getRawUserInfo() != null
        || base.getRawQuery() != null
        || base.getRawFragment() != null
        || !(base.getPath().isEmpty() || base.getPath().equals("/")))
      throw new IllegalArgumentException("Mock providers require a loopback HTTP origin");
    this.provider = provider;
    this.methods = Set.copyOf(methods);
    this.base = base;
    this.http = http;
  }

  @Override
  public String adapterKey() {
    return provider + "-mock";
  }

  @Override
  public boolean supports(Environment env, String operation, String method, String currency) {
    return env == Environment.SANDBOX
        && operation != null
        && Set.of("SALE", "REFUND", "STATUS").contains(operation)
        && method != null
        && methods.contains(method)
        && currency != null
        && Set.of("USD", "EUR").contains(currency);
  }

  @Override
  public ProviderResult initiate(ProviderRequest request) {
    return call(request, false, ProviderRequest.Operation.SALE);
  }

  @Override
  public ProviderResult refund(ProviderRequest request) {
    return call(request, false, ProviderRequest.Operation.REFUND);
  }

  @Override
  public ProviderResult status(ProviderRequest request) {
    return call(request, true, request.operation());
  }

  private ProviderResult call(
      ProviderRequest request, boolean query, ProviderRequest.Operation expected) {
    if (!supports(
        request.environment(),
        query ? "STATUS" : expected.name(),
        request.method(),
        request.currency()))
      return new ProviderResult(
          ProviderResult.Outcome.CONFIGURATION_ERROR, null, "UNSUPPORTED_MOCK_CAPABILITY");
    if (request.operation() != expected)
      throw new IllegalArgumentException("Provider operation mismatch");
    var apiKey = request.credentials().get("api_key");
    UUID account;
    try {
      account = UUID.fromString(request.metadata().get("providerAccountId"));
    } catch (RuntimeException invalid) {
      return configuration("MOCK_ACCOUNT_REQUIRED");
    }
    if (apiKey == null || apiKey.isBlank() || apiKey.length() > 255)
      return configuration("MOCK_API_KEY_REQUIRED");
    if (!query
        && expected == ProviderRequest.Operation.REFUND
        && (request.paymentReference() == null || request.paymentReference().isBlank()))
      return new ProviderResult(
          ProviderResult.Outcome.VALIDATION_REJECTED, null, "ORIGINAL_REFERENCE_REQUIRED");
    try {
      var uri =
          base.resolve(
              "/v1/" + provider + "/operations" + (query ? "/" + request.operationId() : ""));
      var builder =
          HttpRequest.newBuilder(uri)
              .timeout(Duration.ofSeconds(10))
              .header("X-Mock-Account", account.toString())
              .header("X-Mock-Key", apiKey)
              .header("Accept", "application/json");
      if (query) builder.GET();
      else {
        var metadata = new HashMap<>(request.metadata());
        metadata.remove("providerAccountId");
        var body = new HashMap<String, Object>();
        body.put("operationId", request.operationId());
        body.put("kind", expected.name());
        body.put(
            "originalReference",
            expected == ProviderRequest.Operation.REFUND ? request.paymentReference() : null);
        body.put("amount", request.amount().toPlainString());
        body.put("currency", request.currency());
        body.put("method", request.method());
        body.put("metadata", metadata);
        String scenario = request.credentials().getOrDefault("mock_scenario", "SUCCESS");
        if (!Set.of(
                "SUCCESS",
                "DECLINE",
                "PENDING",
                "CUSTOMER_ACTION",
                "TIMEOUT_AFTER_ACCEPT",
                "LOST_CALLBACK",
                "DUPLICATE_CALLBACK",
                "OUT_OF_ORDER",
                "RATE_LIMIT",
                "PENDING_MANUAL",
                "STATUS_LAG",
                "TRANSIENT_BEFORE_ACCEPT")
            .contains(scenario)) return configuration("INVALID_MOCK_SCENARIO");
        body.put("scenario", scenario);
        builder
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
      }
      var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
      byte[] bytes;
      try (var stream = response.body()) {
        bytes = stream.readNBytes(65537);
      }
      if (bytes.length > 65536) return ProviderResult.unknown("MOCK_RESPONSE_TOO_LARGE");
      var node = json.readTree(bytes);
      if (!query
          && (response.statusCode() == 503 || response.statusCode() == 429)
          && node != null
          && Set.of("MOCK_NOT_SUBMITTED", "MOCK_RATE_LIMITED")
              .contains(node.path("code").asString(""))
          && node.has("accepted")
          && node.path("accepted").isBoolean()
          && !node.path("accepted").asBoolean(true))
        return ProviderResult.notSubmitted("MOCK_NOT_SUBMITTED");
      if (response.statusCode() != 200 || node == null)
        return ProviderResult.unknown("MOCK_HTTP_UNCERTAIN");
      if (!request.operationId().toString().equals(node.path("operationId").asString()))
        return ProviderResult.unknown("MOCK_OPERATION_MISMATCH");
      var outcome = ProviderResult.Outcome.valueOf(node.path("outcome").asString());
      if (outcome == ProviderResult.Outcome.UNKNOWN)
        return ProviderResult.unknown("MOCK_OPERATION_NOT_FOUND");
      if (!Set.of(
              ProviderResult.Outcome.CONFIRMED_SUCCESS,
              ProviderResult.Outcome.FINAL_DECLINE,
              ProviderResult.Outcome.PENDING,
              ProviderResult.Outcome.CUSTOMER_ACTION)
          .contains(outcome)) return ProviderResult.unknown("MOCK_INVALID_OUTCOME");
      if (!request.currency().equals(node.path("currency").asString())
          || !expected.name().equals(node.path("kind").asString())
          || new BigDecimal(node.path("amount").asString()).compareTo(request.amount()) != 0)
        return ProviderResult.unknown("MOCK_MONEY_MISMATCH");
      String reference = node.path("reference").asString(null);
      if (request.operationReference() != null && !request.operationReference().equals(reference))
        return ProviderResult.unknown("MOCK_REFERENCE_MISMATCH");
      String action = null;
      if (outcome == ProviderResult.Outcome.CUSTOMER_ACTION) {
        action = node.path("actionUrl").asString(null);
        if (action == null) return ProviderResult.unknown("MOCK_CHECKOUT_REQUIRED");
        var checkout = URI.create(action);
        if (!base.getScheme().equals(checkout.getScheme())
            || !base.getAuthority().equals(checkout.getAuthority())
            || checkout.getRawQuery() != null
            || checkout.getRawFragment() != null
            || !checkout.getPath().startsWith("/checkout/"))
          return ProviderResult.unknown("MOCK_CHECKOUT_ORIGIN_MISMATCH");
        UUID.fromString(checkout.getPath().substring("/checkout/".length()));
      }
      return new ProviderResult(outcome, reference, node.path("code").asString(null), action);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return ProviderResult.unknown("MOCK_INTERRUPTED");
    } catch (Exception failure) {
      return ProviderResult.unknown("MOCK_TRANSPORT_UNCERTAIN");
    }
  }

  private static ProviderResult configuration(String code) {
    return new ProviderResult(ProviderResult.Outcome.CONFIGURATION_ERROR, null, code);
  }
}
