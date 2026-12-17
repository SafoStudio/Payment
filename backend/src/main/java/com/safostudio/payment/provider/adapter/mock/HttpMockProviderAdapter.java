package com.safostudio.payment.provider.adapter.mock;

import com.safostudio.payment.provider.adapter.ProviderAdapter;
import com.safostudio.payment.provider.adapter.ProviderRequest;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Calls the separate mock-providers process; never fabricates a provider result in the hub. */
public final class HttpMockProviderAdapter implements ProviderAdapter {
  private static final String FIELD_ACCEPTED = "accepted";
  private static final String MOCK_CHECKOUT_ORIGIN_MISMATCH = "MOCK_CHECKOUT_ORIGIN_MISMATCH";
  private static final String MOCK_KEY_FENCED = "MOCK_KEY_FENCED";
  private static final Set<String> ALLOWED_SCENARIOS =
      Set.of(
          "SUCCESS",
          "DECLINE",
          "PENDING",
          "CUSTOMER_ACTION",
          "TIMEOUT_AFTER_ACCEPT",
          "LOST_CALLBACK",
          "DUPLICATE_CALLBACK",
          "DUPLICATE_CALLBACK_NEW_EVENT_ID",
          "OUT_OF_ORDER",
          "RATE_LIMIT",
          "PENDING_MANUAL",
          "STATUS_LAG",
          "FENCED_NON_EXECUTION",
          "TRANSIENT_BEFORE_ACCEPT");

  private static final Set<ProviderResult.Outcome> TERMINAL_OUTCOMES =
      Set.of(
          ProviderResult.Outcome.CONFIRMED_SUCCESS,
          ProviderResult.Outcome.FINAL_DECLINE,
          ProviderResult.Outcome.PENDING,
          ProviderResult.Outcome.CUSTOMER_ACTION);

  private final String provider;
  private final Set<String> methods;
  private final URI base;
  private final HttpClient http;
  private final String checkoutPathPrefix;
  private final String operationsPathTemplate;
  private final ObjectMapper json = new ObjectMapper();

  public HttpMockProviderAdapter(
      String provider,
      Set<String> methods,
      URI base,
      HttpClient http,
      String checkoutPathPrefix,
      String operationsPathTemplate) {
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
    if (checkoutPathPrefix == null
        || !checkoutPathPrefix.startsWith("/")
        || !checkoutPathPrefix.endsWith("/"))
      throw new IllegalArgumentException(
          "Checkout path prefix must start and end with '/' (got: " + checkoutPathPrefix + ")");
    if (operationsPathTemplate == null
        || !operationsPathTemplate.startsWith("/")
        || !operationsPathTemplate.contains("%s"))
      throw new IllegalArgumentException(
          "Operations path template must start with '/' and contain '%s'");
    this.provider = provider;
    this.methods = Set.copyOf(methods);
    this.base = base;
    this.http = http;
    this.checkoutPathPrefix = checkoutPathPrefix;
    this.operationsPathTemplate = operationsPathTemplate;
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

    var validation = validateRequest(request, query, expected);
    if (validation != null) return validation;

    UUID account;
    String apiKey;
    try {
      account = UUID.fromString(request.metadata().get("providerAccountId"));
      apiKey = request.credentials().get("api_key");
    } catch (IllegalArgumentException | NullPointerException invalid) {
      return configuration("MOCK_ACCOUNT_REQUIRED");
    }

    try {
      var uri = buildUri(request, query);
      var builder = buildHttpRequest(uri, account, apiKey, query);
      if (!query) {
        var payload = buildPayload(request, expected);
        if (payload.isEmpty()) return configuration("INVALID_MOCK_SCENARIO");
        builder.POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload)));
      }
      var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
      try {
        return interpretResponse(request, response, query, expected);
      } catch (IllegalArgumentException invalidResponse) {
        return ProviderResult.unknown("MOCK_INVALID_RESPONSE");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return ProviderResult.unknown("MOCK_INTERRUPTED");
    } catch (IOException | JacksonException failure) {
      return ProviderResult.unknown("MOCK_TRANSPORT_UNCERTAIN");
    }
  }

  /** Returns a terminal result for pre-flight validation failures, or null if valid. */
  private ProviderResult validateRequest(
      ProviderRequest request, boolean query, ProviderRequest.Operation expected) {
    if (!query
        && expected == ProviderRequest.Operation.REFUND
        && (request.paymentReference() == null || request.paymentReference().isBlank()))
      return new ProviderResult(
          ProviderResult.Outcome.VALIDATION_REJECTED, null, "ORIGINAL_REFERENCE_REQUIRED");
    var apiKey = request.credentials().get("api_key");
    if (apiKey == null || apiKey.isBlank() || apiKey.length() > 255)
      return configuration("MOCK_API_KEY_REQUIRED");
    return null;
  }

  private URI buildUri(ProviderRequest request, boolean query) {
    var path = operationsPathTemplate.formatted(provider);
    return query ? base.resolve(path + "/" + request.operationId()) : base.resolve(path);
  }

  private HttpRequest.Builder buildHttpRequest(
      URI uri, UUID account, String apiKey, boolean query) {
    var builder =
        HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(10))
            .header("X-Mock-Account", account.toString())
            .header("X-Mock-Key", apiKey)
            .header("Accept", "application/json");
    if (query) builder.GET();
    return builder;
  }

  /** Builds the POST body, or an empty map if the scenario is invalid. */
  private Map<String, Object> buildPayload(
      ProviderRequest request, ProviderRequest.Operation expected) {
    String scenario = request.credentials().getOrDefault("mock_scenario", "SUCCESS");
    if (!ALLOWED_SCENARIOS.contains(scenario)) return Map.of();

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
    body.put("scenario", scenario);
    return body;
  }

  private ProviderResult interpretResponse(
      ProviderRequest request,
      HttpResponse<InputStream> response,
      boolean query,
      ProviderRequest.Operation expected)
      throws IOException {
    byte[] bytes;
    try (var stream = response.body()) {
      bytes = stream.readNBytes(65537);
    }
    if (bytes.length > 65536) return ProviderResult.unknown("MOCK_RESPONSE_TOO_LARGE");

    var node = json.readTree(bytes);
    if (isNotSubmitted(request, response, node, query))
      return ProviderResult.notSubmitted("MOCK_NOT_SUBMITTED");
    if (response.statusCode() != 200 || node == null)
      return ProviderResult.unknown("MOCK_HTTP_UNCERTAIN");

    var identityCheck = verifyIdentity(request, node);
    if (identityCheck != null) return identityCheck;

    var outcome = ProviderResult.Outcome.valueOf(node.path("outcome").asString());
    if (outcome == ProviderResult.Outcome.UNKNOWN)
      return ProviderResult.unknown("MOCK_OPERATION_NOT_FOUND");
    if (outcome != ProviderResult.Outcome.NOT_EXECUTED && !TERMINAL_OUTCOMES.contains(outcome))
      return ProviderResult.unknown("MOCK_INVALID_OUTCOME");

    var moneyCheck = verifyMoney(request, node, expected);
    if (moneyCheck != null) return moneyCheck;

    String reference = node.path("reference").asString(null);
    if (outcome == ProviderResult.Outcome.NOT_EXECUTED) {
      if (query
          && expected == ProviderRequest.Operation.SALE
          && request.operationReference() == null
          && reference == null
          && MOCK_KEY_FENCED.equals(node.path("code").asString()))
        return ProviderResult.notExecuted(MOCK_KEY_FENCED);
      return ProviderResult.unknown("MOCK_NON_EXECUTION_UNCONFIRMED");
    }
    if (request.operationReference() != null && !request.operationReference().equals(reference))
      return ProviderResult.unknown("MOCK_REFERENCE_MISMATCH");

    String action = null;
    if (outcome == ProviderResult.Outcome.CUSTOMER_ACTION) {
      action = node.path("actionUrl").asString(null);
      var checkoutCheck = verifyCheckout(action);
      if (checkoutCheck != null) return checkoutCheck;
    }
    return new ProviderResult(outcome, reference, node.path("code").asString(null), action);
  }

  private static boolean isNotSubmitted(
      ProviderRequest request, HttpResponse<?> response, JsonNode node, boolean query) {
    return !query
        && (response.statusCode() == 503 || response.statusCode() == 429)
        && node != null
        && request.operationId().toString().equals(node.path("operationId").asString(""))
        && request.metadata().get("providerAccountId").equals(node.path("accountId").asString(""))
        && "TRANSIENT_FAILURE".equals(node.path("outcome").asString(""))
        && (response.statusCode() == 503 ? "MOCK_NOT_SUBMITTED" : "MOCK_RATE_LIMITED")
            .equals(node.path("code").asString(""))
        && node.has(FIELD_ACCEPTED)
        && node.path(FIELD_ACCEPTED).isBoolean()
        && !node.path(FIELD_ACCEPTED).asBoolean(true);
  }

  private ProviderResult verifyIdentity(ProviderRequest request, JsonNode node) {
    if (!request.operationId().toString().equals(node.path("operationId").asString()))
      return ProviderResult.unknown("MOCK_OPERATION_MISMATCH");
    return null;
  }

  private ProviderResult verifyMoney(
      ProviderRequest request, JsonNode node, ProviderRequest.Operation expected) {
    boolean mismatched =
        !request.currency().equals(node.path("currency").asString())
            || !expected.name().equals(node.path("kind").asString())
            || new BigDecimal(node.path("amount").asString()).compareTo(request.amount()) != 0;
    return mismatched ? ProviderResult.unknown("MOCK_MONEY_MISMATCH") : null;
  }

  /**
   * Validates that the action URL is a well-formed checkout URL on the mock origin with a valid v4
   * UUID. Returns null when valid, otherwise a terminal result.
   */
  private ProviderResult verifyCheckout(String actionUrl) {
    if (actionUrl == null) return ProviderResult.unknown("MOCK_CHECKOUT_REQUIRED");
    var checkout = URI.create(actionUrl);
    boolean badOrigin =
        !base.getScheme().equals(checkout.getScheme())
            || !base.getAuthority().equals(checkout.getAuthority())
            || checkout.getRawQuery() != null
            || checkout.getRawFragment() != null
            || !checkout.getPath().startsWith(checkoutPathPrefix);
    if (badOrigin) return ProviderResult.unknown(MOCK_CHECKOUT_ORIGIN_MISMATCH);
    try {
      UUID checkoutId = UUID.fromString(checkout.getPath().substring(checkoutPathPrefix.length()));
      if (checkoutId.version() != 4) return ProviderResult.unknown(MOCK_CHECKOUT_ORIGIN_MISMATCH);
    } catch (IllegalArgumentException malformed) {
      return ProviderResult.unknown(MOCK_CHECKOUT_ORIGIN_MISMATCH);
    }
    return null;
  }

  private static ProviderResult configuration(String code) {
    return new ProviderResult(ProviderResult.Outcome.CONFIGURATION_ERROR, null, code);
  }
}
