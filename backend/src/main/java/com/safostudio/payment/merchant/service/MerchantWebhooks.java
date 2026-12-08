package com.safostudio.payment.merchant.service;

import com.safostudio.payment.merchant.repository.MerchantWebhookRepository;
import com.safostudio.payment.merchant.repository.MerchantWebhookRepository.Attempt;
import com.safostudio.payment.merchant.repository.MerchantWebhookRepository.Delivery;
import com.safostudio.payment.merchant.repository.MerchantWebhookRepository.Endpoint;
import com.safostudio.payment.merchant.webhook.WebhookDestinationPolicy;
import com.safostudio.payment.merchant.webhook.WebhookSignatures;
import com.safostudio.payment.provider.crypto.CryptoService;
import com.safostudio.payment.shared.cursor.ScopedCursorCodec;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.exception.ErrorCode;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import com.safostudio.payment.shared.security.TenantAuthorization;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NonNull;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class MerchantWebhooks {
  public static final Set<String> EVENTS =
      Set.of(
          "payment.created",
          "payment.updated",
          "payment.captured",
          "payment.funded",
          "refund.requested",
          "refund.approved",
          "refund.updated",
          "refund.cancelled");
  private final MerchantWebhookRepository repository;
  private final ExecutionTransactions transactions;
  private final TenantAuthorization authorization;
  private final WebhookDestinationPolicy destinations;
  private final CryptoService crypto;

  public record Issued(Endpoint endpoint, String secret) {
    @Override
    public @NonNull String toString() {
      return "IssuedWebhook[REDACTED]";
    }
  }

  public record Page(List<Delivery> items, boolean hasMore, String nextCursor) {}

  public List<Endpoint> endpoints() {
    return read(repository::endpoints);
  }

  public Page deliveries(String after) {
    return read(
        () -> {
          var rows = repository.deliveries(ScopedCursorCodec.decode("merchant-webhooks", after));
          var shown = rows.stream().limit(50).toList();
          boolean more = rows.size() > 50;
          var last = shown.isEmpty() ? null : shown.getLast();
          return new Page(
              shown,
              more,
              more && last != null
                  ? ScopedCursorCodec.encode(
                      "merchant-webhooks", Instant.parse(last.createdAt()), last.id())
                  : null);
        });
  }

  public List<Attempt> attempts(UUID delivery) {
    return read(() -> repository.attempts(delivery));
  }

  public Issued create(String url, List<String> events) {
    var context = ExecutionContexts.require();
    if (events == null
        || events.isEmpty()
        || events.size() > 8
        || events.stream().anyMatch(java.util.Objects::isNull)
        || !EVENTS.containsAll(events))
      throw BusinessException.validationError("Invalid webhook subscriptions");
    // Authorization first, DNS outside the transaction, then locked current authority in SQL.
    transactions.read(
        context,
        () -> {
          authorization.require(context, Permissions.Organization.WEBHOOK_WRITE);
          return true;
        });
    try {
      destinations.resolve(url, context.environment());
    } catch (WebhookDestinationPolicy.DnsUnavailable unavailable) {
      throw new IllegalArgumentException("Webhook destination cannot be validated");
    }
    var id = UUID.randomUUID();
    var secret = WebhookSignatures.secret();
    var encrypted =
        crypto.encrypt(
            secret,
            WebhookSignatures.aad(context.organizationId(), context.environment().name(), id, 1));
    return write(
        () -> {
          repository.create(
              id,
              url,
              events.stream().distinct().sorted().toList(),
              encrypted.ciphertext(),
              encrypted.keyVersion());
          return new Issued(repository.endpoint(id), secret);
        });
  }

  public Issued rotate(UUID id, long version) {
    return write(
        () -> {
          var current = repository.endpoint(id);
          var context = ExecutionContexts.require();
          var secret = WebhookSignatures.secret();
          var encrypted =
              crypto.encrypt(
                  secret,
                  WebhookSignatures.aad(
                      context.organizationId(),
                      context.environment().name(),
                      id,
                      current.signingVersion() + 1));
          repository.configure(
              id, version, current.enabled(), encrypted.ciphertext(), encrypted.keyVersion());
          return new Issued(repository.endpoint(id), secret);
        });
  }

  public Endpoint configure(UUID id, long version, boolean enabled) {
    return write(
        () -> {
          repository.configure(id, version, enabled, null, null);
          return repository.endpoint(id);
        });
  }

  public boolean replay(UUID delivery) {
    return write(() -> repository.replay(delivery));
  }

  private <T> T read(java.util.function.Supplier<T> action) {
    var context = ExecutionContexts.require();
    return transactions.read(
        context,
        () -> {
          authorization.require(context, Permissions.Organization.WEBHOOK_READ);
          return action.get();
        });
  }

  private <T> T write(java.util.function.Supplier<T> action) {
    var context = ExecutionContexts.require();
    try {
      return transactions.write(
          context,
          () -> {
            authorization.require(context, Permissions.Organization.WEBHOOK_WRITE);
            return action.get();
          });
    } catch (DuplicateKeyException conflict) {
      throw new BusinessException(
          ErrorCode.CONFLICT, "Webhook version changed or endpoint unavailable");
    }
  }
}
