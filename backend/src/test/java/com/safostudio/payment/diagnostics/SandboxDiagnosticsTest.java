package com.safostudio.payment.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.safostudio.payment.diagnostics.SandboxDiagnostics.Finding;
import com.safostudio.payment.diagnostics.SandboxDiagnostics.Outcome;
import com.safostudio.payment.diagnostics.SandboxDiagnostics.Proposal;
import com.safostudio.payment.diagnostics.SandboxDiagnostics.Source;
import com.safostudio.payment.diagnostics.SandboxDiagnostics.Subject;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.ObjectMapper;

class SandboxDiagnosticsTest {
  private static final ObjectMapper JSON = new ObjectMapper();

  @Test
  void offersInvestigationForTheExistingPaymentAttempt() {
    var facts =
        JSON.readTree(
            """
            {"state":"UNKNOWN","accountingStatus":"NOT_REQUIRED","observation":"UNKNOWN"}
            """);
    assertEquals(
        Set.of(Proposal.REVIEW_EVIDENCE, Proposal.CHECK_EXISTING_ATTEMPT),
        SandboxDiagnostics.allowedProposals(Subject.PAYMENT, facts));
  }

  @Test
  void aResolvedCaseOnlyAllowsReviewingEvidence() {
    var facts = JSON.createObjectNode().put("state", "OPEN").put("code", "FUNDING_MISSING");
    assertEquals(
        Set.of(Proposal.REVIEW_EVIDENCE, Proposal.REVIEW_ACCOUNTING),
        SandboxDiagnostics.allowedProposals(Subject.RECONCILIATION_CASE, facts));

    facts.put("state", "RESOLVED");
    assertEquals(
        Set.of(Proposal.REVIEW_EVIDENCE),
        SandboxDiagnostics.allowedProposals(Subject.RECONCILIATION_CASE, facts));
  }

  @ParameterizedTest
  @CsvSource({
    "UNKNOWN,NOT_REQUIRED,false,PROVIDER_HTTP_TIMEOUT,UNCONFIRMED_TIMEOUT,CHECK_EXISTING_ATTEMPT",
    "PENDING,NOT_REQUIRED,false,MOCK_RESPONSE_LOST,UNCONFIRMED_TIMEOUT,CHECK_EXISTING_ATTEMPT",
    "FAILED,NOT_REQUIRED,false,MOCK_CHECKOUT_EXPIRED,EXPIRED_CHECKOUT,REVIEW_EVIDENCE",
    "SUCCEEDED,POSTING_REQUIRED,false,,CAPTURE_NOT_POSTED,REVIEW_ACCOUNTING",
    "SUCCEEDED,POSTED,true,,REVIEW_REQUIRED,REVIEW_EVIDENCE",
    "CUSTOMER_ACTION,NOT_REQUIRED,false,,REVIEW_REQUIRED,WAIT_FOR_CUSTOMER"
  })
  void derivesTheFindingAndFallbackFromRecordedPaymentFacts(
      String state,
      String accounting,
      boolean posted,
      String error,
      Finding expected,
      Proposal next) {
    var facts =
        JSON.createObjectNode()
            .put("state", state)
            .put("accountingStatus", accounting)
            .put("capturePosted", posted)
            .put("errorCode", error);
    var finding = SandboxDiagnostics.assess(Subject.PAYMENT, facts);
    assertEquals(expected, finding);
    assertEquals(
        next,
        SandboxDiagnostics.fallbackFor(
            finding, SandboxDiagnostics.allowedProposals(Subject.PAYMENT, facts)));
  }

  @Test
  void distinguishesTimeoutOnTheCurrentAttemptFromAnEarlierRoute() {
    var facts =
        JSON.readTree(
            """
            {"state":"UNKNOWN","attempts":[{"observations":[{"errorCode":"PROVIDER_HTTP_TIMEOUT"}]},
            {"observations":[{"errorCode":null}]}]}
            """);
    assertEquals(Finding.REVIEW_REQUIRED, SandboxDiagnostics.assess(Subject.PAYMENT, facts));
    var current =
        JSON.readTree(
            """
            {"state":"PENDING","attempts":[{"observations":[{"errorCode":"PROVIDER_HTTP_TIMEOUT"}]}]}
            """);
    assertEquals(Finding.UNCONFIRMED_TIMEOUT, SandboxDiagnostics.assess(Subject.PAYMENT, current));
  }

  @Test
  void consumesOnlyOneActionFromACompletedModelResponse() throws Exception {
    assertEquals(
        "CHECK_EXISTING_ATTEMPT",
        OllamaDiagnosticModel.parseAction(
            response(true, "{\"action\":\"CHECK_EXISTING_ATTEMPT\"}")));
    assertThrows(
        DiagnosticModel.InvalidResponse.class,
        () ->
            OllamaDiagnosticModel.parseAction(response(false, "{\"action\":\"REVIEW_EVIDENCE\"}")));
    assertThrows(
        DiagnosticModel.InvalidResponse.class,
        () ->
            OllamaDiagnosticModel.parseAction(
                response(true, "{\"action\":\"REVIEW_EVIDENCE\",\"command\":\"post\"}")));
    assertThrows(
        DiagnosticModel.InvalidResponse.class,
        () ->
            OllamaDiagnosticModel.parseAction(
                response(
                    true, "{\"action\":\"REVIEW_EVIDENCE\",\"action\":\"WAIT_FOR_CUSTOMER\"}")));
    assertThrows(
        DiagnosticModel.InvalidResponse.class,
        () ->
            OllamaDiagnosticModel.parseAction(
                "{\"done\":true}{}".getBytes(StandardCharsets.UTF_8)));
  }

  private static byte[] response(boolean done, String action) {
    return JSON.writeValueAsBytes(Map.of("done", done, "response", action));
  }

  @Test
  void rejectsAModelActionThatDoesNotMatchTheEvidence() throws Exception {
    var model = mock(DiagnosticModel.class);
    var jdbc = mock(JdbcTemplate.class);
    var tx = mock(ExecutionTransactions.class);
    var entity = UUID.randomUUID();
    var actor = finance(entity);
    var payment = UUID.randomUUID();
    when(tx.write(eq(actor), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
    when(model.name()).thenReturn("fixture-model");
    when(jdbc.queryForObject(
            eq("SELECT start_sandbox_diagnostic(?,?,?,?,?)::text"),
            eq(String.class),
            any(UUID.class),
            eq("PAYMENT"),
            eq(payment),
            eq("fixture-model"),
            anyString()))
        .thenReturn(
            """
            {"state":"UNKNOWN","accountingStatus":"NOT_REQUIRED","revision":4,"attemptRevision":2}
            """);
    when(model.choose(any(), eq(Set.of(Proposal.REVIEW_EVIDENCE, Proposal.CHECK_EXISTING_ATTEMPT))))
        .thenAnswer(
            call -> {
              var input = call.<tools.jackson.databind.JsonNode>getArgument(0);
              assertFalse(input.has("revision"));
              assertFalse(input.has("attemptRevision"));
              return "REVIEW_ACCOUNTING";
            });
    when(jdbc.queryForObject(
            eq("SELECT finish_sandbox_diagnostic(?,?,?,?,?)"),
            eq(String.class),
            any(UUID.class),
            eq("INVALID_MODEL_RESPONSE"),
            isNull(),
            eq("REVIEW_REQUIRED"),
            eq("CHECK_EXISTING_ATTEMPT")))
        .thenReturn("INVALID_MODEL_RESPONSE");

    var result =
        new SandboxDiagnostics(jdbc, tx, model, new SimpleMeterRegistry(), entity.toString())
            .diagnose(actor, Subject.PAYMENT, payment);
    assertEquals(Outcome.INVALID_MODEL_RESPONSE, result.outcome());
    assertEquals(Source.RULES, result.source());
    assertEquals(Proposal.CHECK_EXISTING_ATTEMPT, result.proposal());
    assertEquals("UNKNOWN", result.evidence().state());
  }

  @Test
  void deniesADifferentEntityBeforeReadingEvidenceOrCallingTheModel() {
    var model = mock(DiagnosticModel.class);
    var jdbc = mock(JdbcTemplate.class);
    var tx = mock(ExecutionTransactions.class);
    var diagnostics =
        new SandboxDiagnostics(
            jdbc, tx, model, new SimpleMeterRegistry(), UUID.randomUUID().toString());
    assertThrows(
        AccessDeniedException.class,
        () -> diagnostics.diagnose(finance(UUID.randomUUID()), Subject.PAYMENT, UUID.randomUUID()));
    verifyNoInteractions(model, jdbc, tx);
  }

  private static ExecutionContext finance(UUID entity) {
    return new ExecutionContext(
        ExecutionContext.Scope.PLATFORM,
        ExecutionContext.Actor.USER,
        UUID.randomUUID(),
        null,
        0,
        null,
        entity,
        ExecutionContext.Environment.SANDBOX,
        Set.of("platform:reconciliation:read"),
        0,
        null,
        null,
        null,
        null,
        null,
        null);
  }
}
