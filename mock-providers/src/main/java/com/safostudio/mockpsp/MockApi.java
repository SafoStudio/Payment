package com.safostudio.mockpsp;

import com.safostudio.mockpsp.Contracts.Account;
import com.safostudio.mockpsp.Contracts.Provider;
import com.safostudio.mockpsp.Contracts.Provision;
import com.safostudio.mockpsp.Contracts.Rejected;
import com.safostudio.mockpsp.Contracts.Reply;
import com.safostudio.mockpsp.Contracts.Request;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

@RestController
public class MockApi {
  private final MockStore store;
  private final byte[] adminKey;
  private final ObjectMapper json = new ObjectMapper();
  private final int lostResponseDelay;

  public MockApi(
      MockStore store,
      @Value("${mock-psp.admin-key}") String adminKey,
      @Value("${mock-psp.lost-response-delay-ms:12000}") int lostResponseDelay) {
    if (adminKey.length() < 16) throw new IllegalArgumentException("Mock admin key too short");
    this.store = store;
    this.adminKey = adminKey.getBytes(StandardCharsets.UTF_8);
    if (lostResponseDelay < 0 || lostResponseDelay > 30000)
      throw new IllegalArgumentException("Invalid mock network delay");
    this.lostResponseDelay = lostResponseDelay;
  }

  @GetMapping("/health")
  public Map<String, String> health() {
    return Map.of("status", "UP", "mode", "MOCK_ONLY");
  }

  @GetMapping("/v1/providers")
  public List<Map<String, Object>> providers() {
    return Arrays.stream(Provider.values())
        .map(
            p ->
                Map.<String, Object>of(
                    "key",
                    p.key,
                    "name",
                    p.label,
                    "methods",
                    p.methods,
                    "currencies",
                    List.of("USD", "EUR"),
                    "environment",
                    "SANDBOX"))
        .toList();
  }

  @PostMapping("/admin/{provider}/accounts")
  public Map<String, String> provision(@PathVariable String provider, HttpServletRequest request)
      throws IOException {
    var value = request.getHeader("X-Mock-Admin-Key");
    if (value == null
        || value.length() > 255
        || !MessageDigest.isEqual(adminKey, value.getBytes(StandardCharsets.UTF_8)))
      throw new Rejected(401, "ADMIN_AUTHENTICATION_REQUIRED");
    store.provision(provider, body(request, Provision.class));
    return Map.of("status", "PROVISIONED");
  }

  @PostMapping("/v1/{provider}/operations")
  public ResponseEntity<?> submit(@PathVariable String provider, HttpServletRequest request)
      throws IOException {
    var account = account(provider, request);
    var command = body(request, Request.class);
    var result = store.submit(account, command, System.currentTimeMillis());
    if (result.transientFailure())
      return ResponseEntity.status(
              command.scenario() == com.safostudio.mockpsp.Contracts.Scenario.RATE_LIMIT
                  ? 429
                  : 503)
          .header("Retry-After", "2")
          .body(
              Map.of(
                  "operationId",
                  command.operationId(),
                  "accountId",
                  account.id(),
                  "outcome",
                  "TRANSIENT_FAILURE",
                  "code",
                  command.scenario() == com.safostudio.mockpsp.Contracts.Scenario.RATE_LIMIT
                      ? "MOCK_RATE_LIMITED"
                      : "MOCK_NOT_SUBMITTED",
                  "accepted",
                  false));
    if (result.lostResponse()) {
      try {
        Thread.sleep(lostResponseDelay);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
      return ResponseEntity.status(504)
          .body(Map.of("outcome", "UNKNOWN", "code", "MOCK_RESPONSE_LOST"));
    }
    return ResponseEntity.ok(result.reply());
  }

  @GetMapping("/v1/{provider}/operations/{operation}")
  public Reply status(
      @PathVariable String provider, @PathVariable UUID operation, HttpServletRequest request) {
    return store.status(account(provider, request), operation, System.currentTimeMillis());
  }

  @GetMapping("/v1/{provider}/operations")
  public List<Reply> operations(@PathVariable String provider, HttpServletRequest request) {
    return store.operations(account(provider, request), System.currentTimeMillis());
  }

  @GetMapping("/v1/{provider}/reports/{reportId}")
  public Contracts.ReportPage report(
      @PathVariable String provider,
      @PathVariable UUID reportId,
      @RequestParam long from,
      @RequestParam long until,
      @RequestParam(defaultValue = "0") int offset,
      @RequestParam(defaultValue = "200") int limit,
      HttpServletRequest request) {
    return store.report(account(provider, request), from, until, reportId, offset, limit);
  }

  @PostMapping("/v1/{provider}/operations/{operation}/complete")
  public Reply complete(
      @PathVariable String provider,
      @PathVariable UUID operation,
      @RequestParam(defaultValue = "true") boolean success,
      HttpServletRequest request) {
    return store.complete(
        account(provider, request), operation, success, System.currentTimeMillis());
  }

  @GetMapping("/v1/{provider}/deliveries")
  public List<Map<String, Object>> deliveries(
      @PathVariable String provider, HttpServletRequest request) {
    return store.deliveries(account(provider, request));
  }

  @PostMapping("/v1/{provider}/deliveries/{delivery}/redeliver")
  public Map<String, String> redeliver(
      @PathVariable String provider, @PathVariable UUID delivery, HttpServletRequest request) {
    store.redeliver(account(provider, request), delivery, System.currentTimeMillis());
    return Map.of("status", "QUEUED");
  }

  @GetMapping(value = "/checkout/{token}", produces = MediaType.TEXT_HTML_VALUE)
  public String checkout(@PathVariable UUID token) {
    var operation = store.checkout(token, System.currentTimeMillis());
    return "<!doctype html><html lang='en'><meta charset='utf-8'><meta name='viewport'"
        + " content='width=device-width'><title>Mock checkout</title><body><h1>"
        + Provider.find(store.deliveryAccount(operation.accountId()).provider()).label
        + " — demo checkout</h1><p>"
        + operation.request().amount()
        + " "
        + operation.request().currency()
        + "</p><p>Simulation only. No card details are collected.</p><form method='post'><button"
        + " name='success' value='true'>Approve</button> <button name='success'"
        + " value='false'>Decline</button></form></body></html>";
  }

  @PostMapping(value = "/checkout/{token}", produces = MediaType.TEXT_HTML_VALUE)
  public String checkoutComplete(@PathVariable UUID token, @RequestParam boolean success) {
    var result = store.completeCheckout(token, success, System.currentTimeMillis());
    return "<!doctype html><html lang='en'><meta charset='utf-8'><title>Mock checkout"
        + " result</title><body><h1>"
        + (result.outcome().equals("CONFIRMED_SUCCESS") ? "Approved" : "Declined")
        + "</h1><p>Return to the hub. It will confirm the result through the provider API or"
        + " webhook.</p></body></html>";
  }

  @ExceptionHandler(Rejected.class)
  public ResponseEntity<Map<String, String>> rejected(Rejected failure) {
    return ResponseEntity.status(failure.status).body(Map.of("code", failure.code));
  }

  private Account account(String provider, HttpServletRequest request) {
    UUID id;
    try {
      id = UUID.fromString(request.getHeader("X-Mock-Account"));
    } catch (RuntimeException invalid) {
      throw new Rejected(401, "INVALID_ACCOUNT_AUTHENTICATION");
    }
    return store.authenticate(provider, id, request.getHeader("X-Mock-Key"));
  }

  private <T> T body(HttpServletRequest request, Class<T> type) throws IOException {
    if (request.getContentLengthLong() > 65536) throw new Rejected(413, "PAYLOAD_TOO_LARGE");
    byte[] bytes = request.getInputStream().readNBytes(65537);
    if (bytes.length == 0 || bytes.length > 65536) throw new Rejected(413, "INVALID_PAYLOAD_SIZE");
    try {
      T parsed = json.readValue(bytes, type);
      if (parsed == null) throw new IllegalArgumentException();
      return parsed;
    } catch (RuntimeException invalid) {
      throw new Rejected(400, "INVALID_REQUEST");
    }
  }
}
