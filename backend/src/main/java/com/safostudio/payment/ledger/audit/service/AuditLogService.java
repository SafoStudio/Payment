package com.safostudio.payment.ledger.audit.service;

import com.safostudio.payment.ledger.audit.domain.AuditLog;
import com.safostudio.payment.ledger.audit.repository.AuditLogRepository;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AuditLogService {

  private final AuditLogRepository auditLogRepository;

  @Transactional(propagation = Propagation.MANDATORY)
  public void recordOrganization(
      UUID organizationId,
      UUID subjectId,
      String action,
      UUID actorId,
      String result,
      String correlationId) {
    AuditLog entry =
        AuditLog.create("ORGANIZATION", subjectId, action, actorId, null, result, null, null, null);
    entry.setOrganizationId(organizationId);
    entry.setCorrelationId(correlationId);
    auditLogRepository.save(entry);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void record(
      String entityType,
      UUID recordId,
      String action,
      UUID actorId,
      String oldData,
      String newData,
      String ipAddress,
      String userAgent) {
    auditLogRepository.save(
        AuditLog.create(
            entityType, recordId, action, actorId, oldData, newData, ipAddress, userAgent, null));
  }
}
