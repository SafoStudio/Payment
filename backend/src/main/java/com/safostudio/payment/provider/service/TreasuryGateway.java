package com.safostudio.payment.provider.service;

import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContexts;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

/** The credentials and HTTP boundary remain inside the provider module. Sandbox protocol only. */
@Service
public class TreasuryGateway {
  private static final String OPERATION_PAYOUT = "PAYOUT";

  public record PayoutRequest(
      UUID operation,
      BigDecimal amount,
      String currency,
      String beneficiary,
      String reference,
      boolean query) {}

  public record Line(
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
      UUID reportId,
      UUID accountId,
      long from,
      long until,
      int total,
      int offset,
      List<Line> lines) {}

  private final ProviderSecrets secrets;
  private final URI base;
  private final ObjectMapper json = new ObjectMapper();
  private final HttpClient http =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(3))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  public TreasuryGateway(
      ProviderSecrets secrets,
      @Value("${payment.mock-providers.base-url:http://127.0.0.1:18090}") URI base) {
    if (!"http".equals(base.getScheme())
        || !Set.of("127.0.0.1", "localhost", "[::1]", "::1").contains(base.getHost())
        || base.getRawUserInfo() != null
        || base.getRawQuery() != null
        || base.getRawFragment() != null
        || !(base.getPath().isEmpty() || base.getPath().equals("/")))
      throw new IllegalArgumentException("Loopback HTTP origin required");
    this.secrets = secrets;
    this.base = base;
  }

  public ProviderResult payout(UUID account, String adapter, PayoutRequest payout) {
    requireBoundary();
    try (var material = secrets.executionSecrets(account, OPERATION_PAYOUT)) {
      UUID operation = payout.operation();
      BigDecimal amount = payout.amount();
      String currency = payout.currency();
      boolean query = payout.query();
      var request =
          authenticated(
              account,
              adapter,
              "/operations" + (query ? "/" + operation : ""),
              material.credentials());
      if (query) request.GET();
      else
        request
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofByteArray(
                    json.writeValueAsBytes(
                        Map.of(
                            "operationId",
                            operation,
                            "kind",
                            OPERATION_PAYOUT,
                            "amount",
                            amount.toPlainString(),
                            "currency",
                            currency,
                            "method",
                            "BANK_TRANSFER",
                            "metadata",
                            Map.of("beneficiaryReference", payout.beneficiary()),
                            "scenario",
                            material.credentials().getOrDefault("mock_scenario", "SUCCESS")))));
      var response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
      byte[] bytes;
      try (var body = response.body()) {
        bytes = body.readNBytes(65537);
      }
      if (response.statusCode() != 200 || bytes.length > 65536)
        return ProviderResult.unknown("TREASURY_HTTP_UNCERTAIN");
      var node = json.readTree(bytes);
      if (!operation.toString().equals(node.path("operationId").asString())
          || !OPERATION_PAYOUT.equals(node.path("kind").asString())
          || !currency.equals(node.path("currency").asString())
          || amount.compareTo(new BigDecimal(node.path("amount").asString())) != 0)
        return ProviderResult.unknown("TREASURY_RESPONSE_MISMATCH");
      String remote = node.path("reference").asString(null);
      if (payout.reference() != null && !payout.reference().equals(remote))
        return ProviderResult.unknown("TREASURY_REFERENCE_MISMATCH");
      var outcome = ProviderResult.Outcome.valueOf(node.path("outcome").asString());
      if (!Set.of(
              ProviderResult.Outcome.CONFIRMED_SUCCESS,
              ProviderResult.Outcome.FINAL_DECLINE,
              ProviderResult.Outcome.PENDING)
          .contains(outcome)) return ProviderResult.unknown("TREASURY_UNCERTAIN");
      return new ProviderResult(outcome, remote, node.path("code").asString(null));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return ProviderResult.unknown("TREASURY_INTERRUPTED");
    } catch (java.io.IOException | RuntimeException uncertain) {
      return ProviderResult.unknown("TREASURY_UNCERTAIN");
    }
  }

  public Report report(
      UUID account, String adapter, UUID report, long from, long until, int offset) {
    requireBoundary();
    try (var material = secrets.executionSecrets(account, "REPORT")) {
      var request =
          authenticated(
                  account,
                  adapter,
                  "/reports/"
                      + report
                      + "?from="
                      + from
                      + "&until="
                      + until
                      + "&offset="
                      + offset
                      + "&limit=200",
                  material.credentials())
              .GET()
              .build();
      var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
      byte[] bytes;
      try (var body = response.body()) {
        bytes = body.readNBytes(1048577);
      }
      if (response.statusCode() != 200 || bytes.length > 1048576)
        throw new IllegalStateException("Report unavailable");
      var page = json.readValue(bytes, Report.class);
      if (page == null
          || !report.equals(page.reportId())
          || !account.equals(page.accountId())
          || from != page.from()
          || until != page.until()
          || offset != page.offset()
          || page.total() < 0
          || page.total() > 1000000
          || page.lines() == null
          || page.lines().size() > 200
          || offset + page.lines().size() > page.total()
          || (page.lines().isEmpty() && offset < page.total()))
        throw new IllegalStateException("Report scope/position mismatch");
      return page;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Report interrupted");
    } catch (java.io.IOException invalid) {
      throw new IllegalStateException("Report unavailable");
    }
  }

  private HttpRequest.Builder authenticated(
      UUID account, String adapter, String path, Map<String, String> credentials) {
    if (!Set.of("atlas-card-mock", "river-bank-mock", "orbit-wallet-mock", "summit-pay-mock")
        .contains(adapter)) throw new IllegalArgumentException("Unsupported treasury adapter");
    var key = credentials.get("api_key");
    if (key == null || key.isBlank() || key.length() > 255)
      throw new IllegalStateException("Provider key unavailable");
    return HttpRequest.newBuilder(
            base.resolve("/v1/" + adapter.substring(0, adapter.length() - 5) + path))
        .timeout(Duration.ofSeconds(10))
        .header("X-Mock-Account", account.toString())
        .header("X-Mock-Key", key)
        .header("Accept", "application/json");
  }

  private static void requireBoundary() {
    if (ExecutionContexts.require().environment() != Environment.SANDBOX)
      throw new IllegalStateException("Sandbox only");
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Network inside transaction");
  }
}
