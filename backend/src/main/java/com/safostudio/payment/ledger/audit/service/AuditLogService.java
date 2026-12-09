package com.safostudio.payment.ledger.audit.service;

import com.safostudio.payment.shared.security.DataScope;
import com.safostudio.payment.shared.security.ExecutionContexts;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AuditLogService {
  private final JdbcTemplate jdbc;

  @Transactional(propagation = Propagation.MANDATORY)
  public void recordAction(UUID subject, String action) {
    var s = DataScope.current();
    var c = ExecutionContexts.require();
    jdbc.update(
        "INSERT INTO audit_log(id,scope_kind,scope_id,organization_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id,causation_id) VALUES(?,?,?,?,?,?,?,?,'SUCCESS',?,?,?,?)",
        UUID.randomUUID(),
        s.kind().name(),
        s.id(),
        s.kind() == com.safostudio.payment.shared.security.ExecutionContext.Scope.ORGANIZATION
            ? s.id()
            : null,
        s.kind() == com.safostudio.payment.shared.security.ExecutionContext.Scope.PLATFORM
            ? s.id()
            : null,
        s.environment().name(),
        subject,
        action,
        c.actor().name(),
        c.actorId(),
        c.correlationId(),
        c.causationId());
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void recordOrganization(
      UUID org, UUID subject, String action, UUID actor, String result, String correlation) {
    var s = DataScope.tenant();
    var c = ExecutionContexts.require();
    if (!s.id().equals(org)
        || !c.actorId().equals(actor)
        || !java.util.Objects.equals(c.correlationId(), correlation))
      throw new AccessDeniedException("Audit scope mismatch");
    jdbc.update(
        "INSERT INTO audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id,causation_id) VALUES(?,'ORGANIZATION',?,?,?,?,?,?,?,?,?,?)",
        UUID.randomUUID(),
        s.id(),
        s.id(),
        s.environment().name(),
        subject,
        action,
        result,
        c.actor().name(),
        c.actorId(),
        correlation,
        c.causationId());
  }
}
