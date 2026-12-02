package com.safostudio.payment.ledger.audit.domain;

import java.time.Instant;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table("audit_log")
public class AuditLog {

  @Id private UUID id;

  private String entityType;

  private UUID recordId;

  private String action;

  private UUID userId;

  private UUID organizationId;

  private String actorKind;

  private String correlationId;

  private String userRole;

  private String oldData;

  private String newData;

  private String ipAddress;

  private String userAgent;

  private UUID outboxEventId;

  private Instant createdAt;

  public static AuditLog create(
      String entityType,
      UUID recordId,
      String action,
      UUID userId,
      String oldData,
      String newData,
      String ipAddress,
      String userAgent,
      UUID outboxEventId) {
    return AuditLog.builder()
        .id(null)
        .entityType(entityType)
        .recordId(recordId)
        .action(action)
        .userId(userId)
        .actorKind("USER")
        .oldData(oldData)
        .newData(newData)
        .ipAddress(ipAddress)
        .userAgent(userAgent)
        .outboxEventId(outboxEventId)
        .createdAt(Instant.now())
        .build();
  }
}
