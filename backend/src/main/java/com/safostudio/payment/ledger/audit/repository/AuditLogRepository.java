package com.safostudio.payment.ledger.audit.repository;

import com.safostudio.payment.shared.security.DataScope;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class AuditLogRepository {
  private final JdbcTemplate jdbc;

  public record Entry(
      UUID id,
      UUID subjectId,
      String action,
      String result,
      String actorKind,
      UUID actorId,
      String correlationId,
      Instant createdAt) {}

  public List<Entry> page(int limit, DataScope.Cursor after) {
    var s = DataScope.current();
    if (limit < 1 || limit > 100) throw new IllegalArgumentException("Limit must be 1..100");
    if (after != null) after.require("audit");
    return jdbc.query(
        "SELECT * FROM audit_log WHERE scope_kind=? AND scope_id=? AND environment=? AND (?::timestamptz IS NULL OR (created_at,id)<(?::timestamptz,?::uuid)) ORDER BY created_at DESC,id DESC LIMIT ?",
        (r, n) ->
            new Entry(
                r.getObject("id", UUID.class),
                r.getObject("subject_id", UUID.class),
                r.getString("action"),
                r.getString("result"),
                r.getString("actor_kind"),
                r.getObject("actor_id", UUID.class),
                r.getString("correlation_id"),
                r.getTimestamp("created_at").toInstant()),
        s.kind().name(),
        s.id(),
        s.environment().name(),
        after == null ? null : Timestamp.from(after.createdAt()),
        after == null ? null : Timestamp.from(after.createdAt()),
        after == null ? null : after.id(),
        limit);
  }
}
