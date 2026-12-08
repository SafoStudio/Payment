package com.safostudio.payment.provider.repository;

import com.safostudio.payment.provider.domain.ProviderEvent;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NonNull;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class ProviderInboxRepository {
  private final JdbcTemplate jdbc;

  public record SigningKey(String ciphertext, int keyVersion, long version) {
    @Override
    public @NonNull String toString() {
      return "SigningKey[REDACTED]";
    }
  }

  public SigningKey mockSigningKey(UUID account, String adapter) {
    return jdbc.queryForObject(
        "SELECT * FROM provider_mock_webhook_secret(?,?)",
        (r, n) -> new SigningKey(r.getString(1), r.getInt(2), r.getLong(3)),
        account,
        adapter);
  }

  public UUID receiveMock(
      UUID account, ProviderEvent event, String hash, String adapter, long signingVersion) {
    var result = event.result();
    return jdbc.queryForObject(
        "SELECT provider_mock_event_receive(?,?,?,?,?,?,?,?,?,?,?,?)",
        UUID.class,
        account,
        event.eventId(),
        event.eventType(),
        event.objectReference(),
        event.providerOperationId(),
        event.operation() == null ? null : event.operation().name(),
        result == null ? null : result.outcome().name(),
        result == null ? null : result.providerReference(),
        result == null ? null : result.code(),
        hash,
        adapter,
        signingVersion);
  }

  public String route(UUID receipt) {
    return jdbc.queryForObject("SELECT provider_event_route(?)", String.class, receipt);
  }

  public Optional<UUID> routeNext() {
    return Optional.ofNullable(
        jdbc.queryForObject("SELECT provider_event_route_next()", UUID.class));
  }

  public UUID receive(UUID trustedAccount, ProviderEvent event, String payloadHash) {
    var result = event.result();
    return jdbc.queryForObject(
        "SELECT provider_event_receive(?,?,?,?,?,?,?,?,?,?)",
        UUID.class,
        trustedAccount,
        event.eventId(),
        event.eventType(),
        event.objectReference(),
        event.providerOperationId(),
        event.operation() == null ? null : event.operation().name(),
        result == null ? null : result.outcome().name(),
        result == null ? null : result.providerReference(),
        result == null ? null : result.code(),
        payloadHash);
  }
}
