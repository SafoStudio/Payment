package com.safostudio.payment.diagnostics;

import com.safostudio.payment.diagnostics.SandboxDiagnostics.Proposal;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
final class OllamaDiagnosticModel implements DiagnosticModel {
  private static final String MODEL = "qwen2.5:1.5b";
  private static final int MAX_RESPONSE_BYTES = 8192;
  private static final Duration TIMEOUT = Duration.ofSeconds(20);
  private static final JsonMapper JSON =
      JsonMapper.builder(
              JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private final HttpClient client =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(2))
          .followRedirects(HttpClient.Redirect.NEVER)
          .proxy(HttpClient.Builder.NO_PROXY)
          .build();

  @Override
  public String name() {
    return MODEL;
  }

  @Override
  public String choose(JsonNode facts, Set<Proposal> options) throws Unavailable, InvalidResponse {
    var schema =
        Map.of(
            "type",
            "object",
            "additionalProperties",
            false,
            "required",
            Set.of("action"),
            "properties",
            Map.of("action", Map.of("type", "string", "enum", options)));
    var requestBody =
        Map.of(
            "model",
            MODEL,
            "stream",
            false,
            "format",
            schema,
            "options",
            Map.of("temperature", 0, "num_predict", 64, "num_ctx", 2048),
            "system",
            """
            Recommend one human investigation step from the supplied options.
            Use the latest state and the recorded observations. A timeout is ambiguous; prefer
            checking the existing attempt when the provider outcome remains unknown.
            Prefer accounting review when a successful payment has no capture journal.
            An expired checkout is final; prefer reviewing its evidence.
            CHECK_EXISTING_ATTEMPT means inspect the existing provider attempt.
            REVIEW_ACCOUNTING means investigate ledger or settlement evidence.
            WAIT_FOR_CUSTOMER means verify any outstanding customer action.
            REVIEW_EVIDENCE means compare records manually when evidence is insufficient.
            Return only the action code in the requested JSON object.
            """,
            "prompt",
            JSON.writeValueAsString(Map.of("facts", facts, "options", options)));
    var request =
        HttpRequest.newBuilder(URI.create("http://diagnostic-model:11434/api/generate"))
            .timeout(TIMEOUT)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(requestBody)))
            .build();
    var body = new ByteArrayOutputStream();
    var response =
        client.sendAsync(
            request,
            info ->
                HttpResponse.BodySubscribers.ofByteArrayConsumer(
                    chunk ->
                        chunk.ifPresent(
                            bytes -> {
                              if (bytes.length > MAX_RESPONSE_BYTES - body.size())
                                throw new IllegalArgumentException("Model response exceeds limit");
                              body.writeBytes(bytes);
                            })));
    try {
      if (response.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS).statusCode() != 200)
        throw new Unavailable();
      return parseAction(body.toByteArray());
    } catch (InterruptedException interrupted) {
      response.cancel(true);
      Thread.currentThread().interrupt();
      throw new Unavailable();
    } catch (ExecutionException | TimeoutException failure) {
      response.cancel(true);
      throw new Unavailable();
    }
  }

  static String parseAction(byte[] response) throws InvalidResponse {
    try {
      var envelope = JSON.readTree(response);
      if (envelope == null
          || !envelope.path("done").isBoolean()
          || !envelope.path("done").asBoolean()
          || !envelope.path("response").isString()) throw new InvalidResponse();
      var result = JSON.readTree(envelope.path("response").asString());
      if (result == null
          || !result.isObject()
          || result.size() != 1
          || !result.path("action").isString()) throw new InvalidResponse();
      return result.path("action").asString();
    } catch (JacksonException invalid) {
      throw new InvalidResponse();
    }
  }
}
