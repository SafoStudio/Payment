package com.safostudio.payment.provider.api;

import com.safostudio.payment.provider.service.MockWebhookGateway;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.Permissions;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Enabled explicitly for the local demo; public input never selects a grant or root signing key.
 */
@RestController
@ConditionalOnProperty(name = "payment.mock-webhooks.enabled", havingValue = "true")
public class MockWebhookController {
  private final MockWebhookSettings settings;
  private final MockWebhookGateway gateway;

  public MockWebhookController(MockWebhookSettings settings, MockWebhookGateway gateway) {
    this.settings = settings;
    this.gateway = gateway;
  }

  @PostMapping("/webhooks/mock/{account}")
  public ResponseEntity<Map<String, UUID>> receive(
      @PathVariable UUID account, HttpServletRequest request) throws IOException {
    var binding =
        settings.bindings().stream()
            .filter(b -> b.accountId().equals(account))
            .findFirst()
            .orElse(null);
    if (binding == null) return ResponseEntity.notFound().build();
    if (request.getContentLengthLong() > 65536) return ResponseEntity.status(413).build();
    var headers = new HashMap<String, List<String>>();
    var names = Collections.list(request.getHeaderNames());
    if (names.size() > 64) return ResponseEntity.status(413).build();
    for (var name : names) headers.put(name, Collections.list(request.getHeaders(name)));
    var context =
        new ExecutionContext(
            ExecutionContext.Scope.PLATFORM,
            ExecutionContext.Actor.SERVICE,
            binding.serviceId(),
            null,
            0,
            null,
            binding.platformEntityId(),
            ExecutionContext.Environment.SANDBOX,
            Set.of(
                Permissions.Platform.PROVIDER_EVENT_INGEST,
                Permissions.Platform.PROVIDER_EVENT_PROCESS),
            binding.grantVersion(),
            "mock-webhook-" + UUID.randomUUID(),
            null,
            binding.grantId(),
            null,
            null,
            null);
    // Checked IOException is handled outside the context supplier without exposing request data.
    try {
      UUID receipt =
          ExecutionContexts.call(
              context,
              () -> {
                try {
                  return gateway.receive(
                      account, binding.provider(), request.getInputStream(), headers);
                } catch (IOException failure) {
                  throw new java.io.UncheckedIOException(failure);
                }
              });
      return ResponseEntity.accepted().body(Map.of("receiptId", receipt));
    } catch (java.io.UncheckedIOException failure) {
      throw failure.getCause();
    }
  }

  @ExceptionHandler(AccessDeniedException.class)
  public ResponseEntity<Void> invalidSignature() {
    return ResponseEntity.status(401).build();
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<Void> invalidPayload() {
    return ResponseEntity.badRequest().build();
  }

  @ExceptionHandler(MockWebhookGateway.RetryRequired.class)
  public ResponseEntity<Void> retryLater() {
    return ResponseEntity.status(503).build();
  }

  @ExceptionHandler({org.springframework.dao.DataAccessException.class, IOException.class})
  public ResponseEntity<Void> temporarilyUnavailable() {
    return ResponseEntity.status(503).build();
  }

  @ExceptionHandler(
      com.safostudio.payment.provider.service.ProviderWebhookIntake.PayloadTooLarge.class)
  public ResponseEntity<Void> payloadTooLarge() {
    return ResponseEntity.status(413).build();
  }
}
