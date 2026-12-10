package com.safostudio.payment.ledger.audit.service;

import com.safostudio.payment.ledger.audit.repository.AuditLogRepository;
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
public class TenantAuditQuery {
  private final AuditLogRepository repository;
  private final ExecutionTransactions transactions;
  private final TenantAuthorization authorization;

  public record Entry(
      UUID id,
      UUID subjectId,
      String action,
      String result,
      String actorKind,
      UUID actorId,
      String correlationId,
      String source,
      UUID serviceGrantId,
      UUID automationRunId,
      UUID initiatedBy,
      UUID approvalId,
      String reasonCode,
      String causationId,
      String createdAt) {}

  public record Page(List<Entry> items, boolean hasMore, String nextCursor) {}

  public Page page(String after) {
    var context = ExecutionContexts.require();
    return transactions.read(
        context,
        () -> {
          authorization.require(context, Permissions.Organization.AUDIT_READ);
          var rows = repository.page(51, ScopedCursorCodec.decode("audit", after));
          var shown = rows.stream().limit(50).toList();
          var items =
              shown.stream()
                  .map(
                      r ->
                          new Entry(
                              r.id(),
                              r.subjectId(),
                              r.action(),
                              r.result(),
                              r.actorKind(),
                              r.actorId(),
                              r.correlationId(),
                              r.source(),
                              r.serviceGrantId(),
                              r.automationRunId(),
                              r.initiatedBy(),
                              r.approvalId(),
                              r.reasonCode(),
                              r.causationId(),
                              r.createdAt().toString()))
                  .toList();
          boolean more = rows.size() > 50;
          var last = shown.isEmpty() ? null : shown.getLast();
          return new Page(
              items,
              more,
              more && last != null
                  ? ScopedCursorCodec.encode("audit", last.createdAt(), last.id())
                  : null);
        });
  }
}
