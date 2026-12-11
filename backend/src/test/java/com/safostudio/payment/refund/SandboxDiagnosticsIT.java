package com.safostudio.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.safostudio.payment.shared.security.ExecutionContext;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import tools.jackson.databind.ObjectMapper;

class SandboxDiagnosticsIT extends RefundFixture {
  private static final ObjectMapper JSON = new ObjectMapper();
  private UUID report;
  private UUID reconciliationCase;

  @BeforeEach
  void diagnosticFixture() {
    finance = financeContext(entity, ExecutionContext.Environment.SANDBOX);
    report = UUID.randomUUID();
    reconciliationCase = UUID.randomUUID();
    ownerJdbc()
        .update(
            """
            INSERT INTO settlement_reports(id,platform_entity_id,environment,provider_account_id,
                period_from,period_until,provenance,expected_count,imported_by)
            VALUES(?,?,'SANDBOX',?,0,1,'MOCK_PSP_AUTHENTICATED_API_V1',0,?)
            """,
            report,
            entity,
            root,
            bob);
    ownerJdbc()
        .update(
            """
            INSERT INTO reconciliation_cases(id,report_id,organization_id,platform_entity_id,
                environment,category,code,severity,reason)
            VALUES(?,?,?,?,'SANDBOX','SETTLEMENT','FUNDING_MISSING','WARNING','operator-only detail')
            """,
            reconciliationCase,
            report,
            org,
            entity);
  }

  @Test
  void checksCurrentScopeAndOnlyExposesNormalizedFacts() {
    var paymentFacts = JSON.readTree(start(finance, UUID.randomUUID(), "PAYMENT", payment));
    assertEquals("SUCCEEDED", paymentFacts.path("state").asString());
    assertFalse(paymentFacts.has("paymentId"));
    assertFalse(paymentFacts.has("organizationId"));
    var caseFacts =
        JSON.readTree(start(finance, UUID.randomUUID(), "RECONCILIATION_CASE", reconciliationCase));
    assertEquals("FUNDING_MISSING", caseFacts.path("code").asString());
    assertFalse(caseFacts.has("reason"));
    assertNull(
        start(
            financeContext(UUID.randomUUID(), ExecutionContext.Environment.SANDBOX),
            UUID.randomUUID(),
            "PAYMENT",
            payment));
    assertThrows(
        DataAccessException.class, () -> start(tenant, UUID.randomUUID(), "PAYMENT", payment));
    assertThrows(
        DataAccessException.class,
        () ->
            start(
                financeContext(entity, ExecutionContext.Environment.LIVE),
                UUID.randomUUID(),
                "PAYMENT",
                payment));
  }

  @Test
  void finalizesOnceAndDiscardsAProposalWhenCaseEvidenceChanges() {
    var completed = UUID.randomUUID();
    start(finance, completed, "RECONCILIATION_CASE", reconciliationCase);
    assertEquals("PROPOSED", finish(completed, "PROPOSED", "REVIEW_ACCOUNTING"));
    assertNull(finish(completed, "MODEL_UNAVAILABLE", null));
    assertEquals("REVIEW_ACCOUNTING", auditField(completed, "proposal"));

    var stale = UUID.randomUUID();
    start(finance, stale, "RECONCILIATION_CASE", reconciliationCase);
    ownerJdbc()
        .update(
            "UPDATE reconciliation_cases SET state='REVIEWED',version=version+1 WHERE id=?",
            reconciliationCase);
    assertEquals("STALE_EVIDENCE", finish(stale, "PROPOSED", "REVIEW_ACCOUNTING"));
    assertNull(auditField(stale, "proposal"));
  }

  @Test
  void recordsModelFailureAndRechecksRevokedRoleBeforePublishingResults() {
    var unavailable = UUID.randomUUID();
    start(finance, unavailable, "PAYMENT", payment);
    assertEquals("MODEL_UNAVAILABLE", finish(unavailable, "MODEL_UNAVAILABLE", null));
    assertEquals("MODEL_UNAVAILABLE", auditField(unavailable, "outcome"));

    var revoked = UUID.randomUUID();
    start(finance, revoked, "PAYMENT", payment);
    ownerJdbc().update("DELETE FROM platform_user_roles WHERE user_id=?", bob);
    assertThrows(DataAccessException.class, () -> finish(revoked, "PROPOSED", "REVIEW_EVIDENCE"));
    assertNull(auditField(revoked, "outcome"));
  }

  private String start(ExecutionContext actor, UUID id, String kind, UUID subject) {
    return tx.write(
        actor,
        () ->
            runtime.queryForObject(
                "SELECT start_sandbox_diagnostic(?,?,?,?,?)::text",
                String.class,
                id,
                kind,
                subject,
                "fixture-model",
                "fixture-policy"));
  }

  private String finish(UUID id, String outcome, String proposal) {
    return tx.write(
        finance,
        () ->
            runtime.queryForObject(
                "SELECT finish_sandbox_diagnostic(?,?,?)", String.class, id, outcome, proposal));
  }

  private String auditField(UUID id, String field) {
    return ownerJdbc()
        .queryForObject(
            "SELECT to_jsonb(r) ->> ? FROM sandbox_diagnostic_runs r WHERE id=?",
            String.class,
            field,
            id);
  }

  private ExecutionContext financeContext(UUID platform, ExecutionContext.Environment environment) {
    return new ExecutionContext(
        finance.scope(),
        finance.actor(),
        finance.actorId(),
        finance.actorEmail(),
        finance.authenticationVersion(),
        null,
        platform,
        environment,
        Set.of("platform:reconciliation:read"),
        finance.authorizationVersion(),
        finance.correlationId(),
        null,
        null,
        null,
        null,
        finance.authenticatedAt());
  }
}
