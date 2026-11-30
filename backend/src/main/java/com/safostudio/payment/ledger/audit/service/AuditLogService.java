package com.safostudio.payment.ledger.audit.service;

import com.safostudio.payment.ledger.audit.domain.AuditLog;
import com.safostudio.payment.ledger.audit.repository.AuditLogRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class AuditLogService {

  private final AuditLogRepository auditLogRepository;

  @Transactional(propagation = Propagation.MANDATORY)
  public void record(String entityType, UUID recordId, String action, UUID actorId,
                     String oldData, String newData, String ipAddress, String userAgent) {
    auditLogRepository.save(AuditLog.create(entityType, recordId, action, actorId,
            oldData, newData, ipAddress, userAgent, null));
  }
}
