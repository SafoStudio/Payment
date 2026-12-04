package com.safostudio.payment.ledger.idempotency.repository;

import com.safostudio.payment.shared.security.DataScope;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class IdempotencyRepository {
  private final JdbcTemplate jdbc;

  public record Stored(String fingerprint, String status, String response) {}

  public boolean reserve(String operation, String key, String fingerprint, Instant expires) {
    var s = DataScope.tenant();
    return jdbc.update(
            "INSERT INTO idempotency_keys(organization_id,environment,operation,idempotency_key,request_fingerprint,expires_at) VALUES(?,?,?,?,?,?) ON CONFLICT(organization_id,environment,operation,idempotency_key) DO NOTHING",
            s.id(),
            s.environment().name(),
            operation,
            key,
            fingerprint,
            Timestamp.from(expires))
        == 1;
  }

  public Optional<Stored> find(String operation, String key) {
    var s = DataScope.tenant();
    return jdbc
        .query(
            "SELECT request_fingerprint,status,response::text FROM idempotency_keys WHERE organization_id=? AND environment=? AND operation=? AND idempotency_key=?",
            (r, n) -> new Stored(r.getString(1), r.getString(2), r.getString(3)),
            s.id(),
            s.environment().name(),
            operation,
            key)
        .stream()
        .findFirst();
  }

  public boolean complete(String operation, String key, String fingerprint, String response) {
    var s = DataScope.tenant();
    return jdbc.update(
            "UPDATE idempotency_keys SET status='SUCCEEDED',response=?::jsonb WHERE organization_id=? AND environment=? AND operation=? AND idempotency_key=? AND request_fingerprint=? AND status='PROCESSING'",
            response,
            s.id(),
            s.environment().name(),
            operation,
            key,
            fingerprint)
        == 1;
  }

  public int deleteExpired(Instant now) {
    var s = DataScope.tenant();
    return jdbc.update(
        "DELETE FROM idempotency_keys WHERE organization_id=? AND environment=? AND status='SUCCEEDED' AND expires_at<?",
        s.id(),
        s.environment().name(),
        Timestamp.from(now));
  }
}
