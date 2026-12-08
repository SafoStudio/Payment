package com.safostudio.payment.merchant.service;

import com.safostudio.payment.merchant.domain.ApiKeyToken;
import com.safostudio.payment.merchant.repository.ApiKeyRepository;
import com.safostudio.payment.shared.cursor.ScopedCursorCodec;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.exception.ErrorCode;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import com.safostudio.payment.shared.security.TenantAuthorization;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NonNull;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ApiKeys {
  private final ExecutionTransactions transactions;
  private final ApiKeyRepository repository;
  private final TenantAuthorization authorization;

  public record Issued(ApiKeyRepository.Metadata key, String secret) {
    @Override
    public @NonNull String toString() {
      return "IssuedApiKey[REDACTED]";
    }
  }

  public record Page(List<ApiKeyRepository.Metadata> items, boolean hasMore, String nextCursor) {}

  public List<ApiKeyRepository.Metadata> list() {
    return page(null).items();
  }

  public Page page(String after) {
    var context = ExecutionContexts.require();
    return transactions.read(
        context,
        () -> {
          authorization.require(context, Permissions.Organization.API_KEY_READ);
          var rows = repository.page(ScopedCursorCodec.decode("merchant-api-keys", after));
          var shown = rows.stream().limit(50).toList();
          boolean more = rows.size() > 50;
          var last = shown.isEmpty() ? null : shown.getLast();
          return new Page(
              shown,
              more,
              more && last != null
                  ? ScopedCursorCodec.encode(
                      "merchant-api-keys", Instant.parse(last.createdAt()), last.id())
                  : null);
        });
  }

  public Issued issue(String label, List<String> scopes, Instant expires) {
    if (label == null
        || label.isBlank()
        || label.length() > 100
        || scopes == null
        || scopes.isEmpty()
        || scopes.size() > 4
        || scopes.stream().anyMatch(java.util.Objects::isNull)
        || !Set.of(
                Permissions.Organization.PAYMENT_READ,
                Permissions.Organization.REFUND_READ,
                Permissions.Organization.PAYMENT_CREATE,
                Permissions.Organization.REFUND_REQUEST)
            .containsAll(scopes)
        || scopes.contains(Permissions.Organization.REFUND_REQUEST)
            && !scopes.contains(Permissions.Organization.REFUND_READ)
        || !scopes.contains(Permissions.Organization.PAYMENT_READ))
      throw BusinessException.validationError("Invalid merchant API key policy");
    expiry(expires);
    var token = ApiKeyToken.generate();
    var context = ExecutionContexts.require();
    return transactions.write(
        context,
        () -> {
          authorization.require(context, Permissions.Organization.API_KEY_WRITE);
          repository.issue(
              token, label.strip(), scopes.stream().distinct().sorted().toList(), expires);
          return new Issued(repository.metadata(token.id()), token.secret());
        });
  }

  public Issued rotate(UUID previous, Instant expires) {
    expiry(expires);
    var token = ApiKeyToken.generate();
    var context = ExecutionContexts.require();
    try {
      return transactions.write(
          context,
          () -> {
            authorization.require(context, Permissions.Organization.API_KEY_WRITE);
            repository.rotate(previous, token, expires);
            return new Issued(repository.metadata(token.id()), token.secret());
          });
    } catch (DuplicateKeyException stale) {
      throw new BusinessException(ErrorCode.CONFLICT, "API key is no longer active");
    }
  }

  public boolean revoke(UUID id) {
    var context = ExecutionContexts.require();
    return transactions.write(
        context,
        () -> {
          authorization.require(context, Permissions.Organization.API_KEY_WRITE);
          return repository.revoke(id);
        });
  }

  private static void expiry(Instant value) {
    if (value == null
        || !value.isAfter(Instant.now())
        || value.isAfter(Instant.now().plus(365, ChronoUnit.DAYS)))
      throw BusinessException.validationError("API key expiry must be within one year");
  }
}
