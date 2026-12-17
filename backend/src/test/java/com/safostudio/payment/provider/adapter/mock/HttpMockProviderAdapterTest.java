package com.safostudio.payment.provider.adapter.mock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.safostudio.payment.provider.adapter.ProviderRequest;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class HttpMockProviderAdapterTest {
  final ObjectMapper json = new ObjectMapper();
  final UUID key = UUID.randomUUID();
  final UUID account = UUID.randomUUID();
  final AtomicInteger status = new AtomicInteger(200);
  final AtomicReference<String> response = new AtomicReference<>();
  final AtomicReference<String> body = new AtomicReference<>();
  final AtomicReference<String> path = new AtomicReference<>();
  final AtomicReference<String> accountHeader = new AtomicReference<>();
  final AtomicInteger requests = new AtomicInteger();
  HttpServer server;
  HttpMockProviderAdapter adapter;

  @BeforeEach
  void fixture() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          requests.incrementAndGet();
          path.set(exchange.getRequestURI().getPath());
          body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          accountHeader.set(exchange.getRequestHeaders().getFirst("X-Mock-Account"));
          byte[] bytes = response.get().getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(status.get(), bytes.length);
          try (var stream = exchange.getResponseBody()) {
            stream.write(bytes);
          }
        });
    server.start();
    adapter =
        new HttpMockProviderAdapter(
            "atlas-card",
            Set.of("CARD"),
            URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
            HttpClient.newHttpClient(),
            "/checkout/",
            "/v1/%s/operations");
    reply("100", "USD", "SALE", "remote");
  }

  @AfterEach
  void close() {
    server.stop(0);
  }

  @Test
  void submissionUsesStableKeyExactRootAndOnlyNonSensitivePaymentFields() {
    var result =
        adapter.initiate(request(Environment.SANDBOX, ProviderRequest.Operation.SALE, null, null));
    assertEquals(ProviderResult.Outcome.CONFIRMED_SUCCESS, result.outcome());
    var sent = json.readTree(body.get());
    assertEquals(key.toString(), sent.path("operationId").asString());
    assertEquals(account.toString(), accountHeader.get());
    assertEquals("merchant-1", sent.path("metadata").path("bindingId").asString());
    assertFalse(sent.path("metadata").has("providerAccountId"));
    assertFalse(body.get().contains("local-demo-api-key"));
    assertFalse(sent.has("credentials"));
    assertFalse(sent.has("pan"));
  }

  @Test
  void refundAndStatusKeepOriginalChargeAndCurrentOperationReferencesSeparate() {
    reply("100", "USD", "REFUND", "refund-remote");
    var request =
        request(Environment.SANDBOX, ProviderRequest.Operation.REFUND, "original-charge", null);
    assertEquals(ProviderResult.Outcome.CONFIRMED_SUCCESS, adapter.refund(request).outcome());
    assertEquals("original-charge", json.readTree(body.get()).path("originalReference").asString());
    assertEquals(ProviderResult.Outcome.CONFIRMED_SUCCESS, adapter.status(request).outcome());
    assertEquals("/v1/atlas-card/operations/" + key, path.get());
    assertEquals("", body.get());
  }

  @Test
  void onlyExplicitPreAcceptanceFailurePermitsRetryAndAllAmbiguousErrorsStayUnknown() {
    status.set(503);
    var rejection =
        new java.util.HashMap<String, Object>(
            Map.of(
                "operationId", key,
                "accountId", account,
                "outcome", "TRANSIENT_FAILURE",
                "accepted", false,
                "code", "MOCK_NOT_SUBMITTED"));
    response.set(json.writeValueAsString(rejection));
    assertEquals(
        ProviderResult.Outcome.TRANSIENT_FAILURE,
        adapter
            .initiate(request(Environment.SANDBOX, ProviderRequest.Operation.SALE, null, null))
            .outcome());
    var sale = request(Environment.SANDBOX, ProviderRequest.Operation.SALE, null, null);
    for (String field : new String[] {"accountId", "operationId"}) {
      var mismatched = new java.util.HashMap<>(rejection);
      mismatched.put(field, UUID.randomUUID());
      response.set(json.writeValueAsString(mismatched));
      assertEquals(ProviderResult.Outcome.UNKNOWN, adapter.initiate(sale).outcome());
    }
    for (int code : new int[] {503, 504, 409, 401, 500}) {
      status.set(code);
      response.set("{\"code\":\"UNCERTAIN\"}");
      assertEquals(
          ProviderResult.Outcome.UNKNOWN,
          adapter
              .initiate(request(Environment.SANDBOX, ProviderRequest.Operation.SALE, null, null))
              .outcome());
    }
  }

  @Test
  void wrongMoneyOperationKeyAndReferenceCannotBecomeAuthoritativeSuccess() {
    for (var values :
        new String[][] {
          {"101", "USD", "SALE", "remote"},
          {"100", "EUR", "SALE", "remote"},
          {"100", "USD", "REFUND", "remote"}
        }) {
      reply(values[0], values[1], values[2], values[3]);
      assertEquals(
          ProviderResult.Outcome.UNKNOWN,
          adapter
              .initiate(request(Environment.SANDBOX, ProviderRequest.Operation.SALE, null, null))
              .outcome());
    }
    reply("100", "USD", "SALE", "wrong-ref");
    assertEquals(
        ProviderResult.Outcome.UNKNOWN,
        adapter
            .status(
                request(Environment.SANDBOX, ProviderRequest.Operation.SALE, null, "expected-ref"))
            .outcome());
    response.set(response.get().replace(key.toString(), UUID.randomUUID().toString()));
    assertEquals(
        ProviderResult.Outcome.UNKNOWN,
        adapter
            .status(request(Environment.SANDBOX, ProviderRequest.Operation.SALE, null, null))
            .outcome());
  }

  @Test
  void mocksRejectLiveUnsupportedCapabilitiesAndExternalOriginsWithoutNetworkCalls() {
    assertFalse(adapter.supports(Environment.LIVE, "SALE", "CARD", "USD"));
    assertFalse(adapter.supports(Environment.SANDBOX, "PROVIDER_INITIATED_REFUND", "CARD", "USD"));
    assertFalse(adapter.supports(Environment.SANDBOX, "SALE", "WALLET", "USD"));
    assertEquals(
        ProviderResult.Outcome.CONFIGURATION_ERROR,
        adapter
            .initiate(request(Environment.LIVE, ProviderRequest.Operation.SALE, null, null))
            .outcome());
    assertEquals(0, requests.get());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new HttpMockProviderAdapter(
                "atlas-card",
                Set.of("CARD"),
                URI.create("https://example.com"),
                HttpClient.newHttpClient(),
                "/checkout/",
                "/v1/%s/operations"));
  }

  @Test
  void malformedOversizedAndMissingStatusResponsesStayUncertain() {
    var request = request(Environment.SANDBOX, ProviderRequest.Operation.SALE, null, null);
    for (String invalid : new String[] {"{", "x".repeat(65537), "{}"}) {
      response.set(invalid);
      assertEquals(ProviderResult.Outcome.UNKNOWN, adapter.status(request).outcome());
    }
    response.set(
        "{\"operationId\":\""
            + key
            + "\",\"outcome\":\"UNKNOWN\",\"code\":\"MOCK_OPERATION_NOT_FOUND\"}");
    assertEquals(ProviderResult.Outcome.UNKNOWN, adapter.status(request).outcome());
    reply("invalid", "USD", "SALE", "remote");
    assertEquals(ProviderResult.Outcome.UNKNOWN, adapter.status(request).outcome());
    reply("100", "USD", "SALE", "remote");
    response.set(response.get().replace("CONFIRMED_SUCCESS", "UNRECOGNIZED_OUTCOME"));
    assertEquals(ProviderResult.Outcome.UNKNOWN, adapter.status(request).outcome());
  }

  private void reply(String amount, String currency, String kind, String reference) {
    response.set(
        json.writeValueAsString(
            Map.of(
                "operationId",
                key,
                "reference",
                reference,
                "outcome",
                "CONFIRMED_SUCCESS",
                "amount",
                amount,
                "currency",
                currency,
                "kind",
                kind)));
  }

  @Test
  void hostedActionIsReturnedOnlyForTheConfiguredProviderOrigin() {
    String url =
        "http://127.0.0.1:" + server.getAddress().getPort() + "/checkout/" + UUID.randomUUID();
    var data =
        new java.util.HashMap<String, Object>(
            Map.of(
                "operationId",
                key,
                "reference",
                "remote",
                "outcome",
                "CUSTOMER_ACTION",
                "amount",
                "100",
                "currency",
                "USD",
                "kind",
                "SALE",
                "actionUrl",
                url));
    response.set(json.writeValueAsString(data));
    var instruction =
        adapter.initiate(request(Environment.SANDBOX, ProviderRequest.Operation.SALE, null, null));
    assertEquals(ProviderResult.Outcome.CUSTOMER_ACTION, instruction.outcome());
    assertEquals(url, instruction.customerActionUrl());
    data.put("actionUrl", "https://untrusted.example/checkout/" + UUID.randomUUID());
    response.set(json.writeValueAsString(data));
    assertEquals(
        ProviderResult.Outcome.UNKNOWN,
        adapter
            .initiate(request(Environment.SANDBOX, ProviderRequest.Operation.SALE, null, null))
            .outcome());
  }

  @Test
  void hostedActionUsesTheConfiguredCheckoutPathPrefix() {
    var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    var configuredAdapter =
        new HttpMockProviderConfiguration(origin, "/custom/checkout/", "/v1/%s/operations")
            .atlasCardMock();
    var checkoutId = UUID.randomUUID();
    var request = request(Environment.SANDBOX, ProviderRequest.Operation.SALE, null, null);
    for (String prefix : new String[] {"/custom/checkout/", "/checkout/"}) {
      String url = origin.resolve(prefix + checkoutId).toString();
      response.set(
          json.writeValueAsString(
              Map.of(
                  "operationId", key,
                  "reference", "remote",
                  "outcome", "CUSTOMER_ACTION",
                  "amount", "100",
                  "currency", "USD",
                  "kind", "SALE",
                  "actionUrl", url)));
      var result = configuredAdapter.initiate(request);
      if (prefix.equals("/custom/checkout/")) {
        assertEquals(ProviderResult.Outcome.CUSTOMER_ACTION, result.outcome());
        assertEquals(url, result.customerActionUrl());
      } else {
        assertEquals(ProviderResult.Outcome.UNKNOWN, result.outcome());
        assertEquals("MOCK_CHECKOUT_ORIGIN_MISMATCH", result.code());
      }
    }
  }

  private ProviderRequest request(
      Environment env, ProviderRequest.Operation kind, String original, String current) {
    return new ProviderRequest(
        env,
        UUID.randomUUID(),
        key,
        kind,
        original,
        current,
        new java.math.BigDecimal("100"),
        "USD",
        "CARD",
        null,
        Map.of("providerAccountId", account.toString(), "bindingId", "merchant-1"),
        Map.of("api_key", "local-demo-api-key-123456"));
  }
}
