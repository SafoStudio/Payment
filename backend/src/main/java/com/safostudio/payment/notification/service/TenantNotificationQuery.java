package com.safostudio.payment.notification.service;

import com.safostudio.payment.notification.domain.NotificationReadResult;
import com.safostudio.payment.notification.repository.NotificationRepository;
import com.safostudio.payment.shared.cursor.ScopedCursorCodec;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import com.safostudio.payment.shared.security.TenantAuthorization;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class TenantNotificationQuery {
  private final NotificationRepository repository;
  private final ExecutionTransactions transactions;
  private final TenantAuthorization authorization;

  public record Entry(UUID id, String message, String readAt, String createdAt) {}

  public record Page(List<Entry> items, boolean hasMore, String nextCursor) {}

  public Page page(String after) {
    var context = ExecutionContexts.require();
    return transactions.read(
        context,
        () -> {
          authorization.require(context, Permissions.Organization.NOTIFICATION_READ);
          String resource = "notifications:" + context.actorId();
          var rows = repository.page(51, ScopedCursorCodec.decode(resource, after));
          var shown = rows.stream().limit(50).toList();
          var items =
              shown.stream()
                  .map(
                      r ->
                          new Entry(
                              r.id(),
                              r.message(),
                              r.readAt() == null ? null : r.readAt().toString(),
                              r.createdAt().toString()))
                  .toList();
          boolean more = rows.size() > 50;
          var last = shown.isEmpty() ? null : shown.getLast();
          return new Page(
              items,
              more,
              more && last != null
                  ? ScopedCursorCodec.encode(resource, last.createdAt(), last.id())
                  : null);
        });
  }

  public NotificationReadResult markRead(UUID id) {
    var context = ExecutionContexts.require();
    return transactions.write(
        context,
        () -> {
          authorization.require(context, Permissions.Organization.NOTIFICATION_READ);
          return repository.markRead(id);
        });
  }
}
