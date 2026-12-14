package com.safostudio.payment.notification.repository;

import com.safostudio.payment.shared.security.DataScope;
import com.safostudio.payment.shared.security.ExecutionContexts;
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
public class NotificationRepository {
  private final JdbcTemplate jdbc;

  public record Notification(UUID id, String message, Instant readAt, Instant createdAt) {}

  public record ReadResult(boolean found, Instant readAt) {}

  public List<Notification> page(int limit, DataScope.Cursor after) {
    var s = DataScope.tenant();
    var actor = ExecutionContexts.require().actorId();
    if (limit < 1 || limit > 100) throw new IllegalArgumentException("Limit must be 1..100");
    if (after != null) after.require("notifications:" + actor);
    return jdbc.query(
        "SELECT * FROM notifications WHERE organization_id=? AND environment=? AND recipient_id=? AND (?::timestamptz IS NULL OR (created_at,id)<(?::timestamptz,?::uuid)) ORDER BY created_at DESC,id DESC LIMIT ?",
        (r, n) ->
            new Notification(
                r.getObject("id", UUID.class),
                r.getString("message"),
                r.getTimestamp("read_at") == null ? null : r.getTimestamp("read_at").toInstant(),
                r.getTimestamp("created_at").toInstant()),
        s.id(),
        s.environment().name(),
        actor,
        after == null ? null : Timestamp.from(after.createdAt()),
        after == null ? null : Timestamp.from(after.createdAt()),
        after == null ? null : after.id(),
        limit);
  }

  public ReadResult markRead(UUID id) {
    var s = DataScope.tenant();
    return jdbc
        .query(
            "UPDATE notifications SET read_at=COALESCE(read_at,now()) WHERE organization_id=? AND environment=? AND recipient_id=? AND id=? RETURNING read_at",
            (r, n) -> new ReadResult(true, r.getTimestamp(1).toInstant()),
            s.id(),
            s.environment().name(),
            ExecutionContexts.require().actorId(),
            id)
        .stream()
        .findFirst()
        .orElseGet(() -> new ReadResult(false, null));
  }

  public boolean deliver(UUID event, UUID recipient, String message) {
    DataScope.tenant();
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT deliver_notification(?,?,?)", Boolean.class, event, recipient, message));
  }
}
