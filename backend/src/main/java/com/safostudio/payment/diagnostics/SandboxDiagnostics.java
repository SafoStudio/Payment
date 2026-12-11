package com.safostudio.payment.diagnostics;

import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Actor;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContext.Scope;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class SandboxDiagnostics {
  private static final String POLICY_VERSION = "operator-investigation-v1";
  private static final ObjectMapper JSON = new ObjectMapper();
  private final Semaphore capacity = new Semaphore(1);
  private final JdbcTemplate jdbc;
  private final ExecutionTransactions transactions;
  private final DiagnosticModel model;
  private final UUID sandboxEntity;

  public enum Subject {
    PAYMENT,
    RECONCILIATION_CASE
  }

  public enum Proposal {
    CHECK_EXISTING_ATTEMPT,
    REVIEW_ACCOUNTING,
    WAIT_FOR_CUSTOMER,
    REVIEW_EVIDENCE
  }

  public enum Outcome {
    BUSY,
    UNAVAILABLE,
    PROPOSED,
    MODEL_UNAVAILABLE,
    INVALID_MODEL_RESPONSE,
    STALE_EVIDENCE
  }

  public record Result(UUID runId, Outcome outcome, Proposal proposal, String evidenceCode) {}

  SandboxDiagnostics(
      JdbcTemplate jdbc,
      ExecutionTransactions transactions,
      DiagnosticModel model,
      @Value("${payment.diagnostics.sandbox-entity:}") String sandboxEntity) {
    this.jdbc = jdbc;
    this.transactions = transactions;
    this.model = model;
    this.sandboxEntity = sandboxEntity.isBlank() ? null : UUID.fromString(sandboxEntity);
  }

  public boolean available(ExecutionContext context) {
    return sandboxEntity != null
        && context.scope() == Scope.PLATFORM
        && context.actor() == Actor.USER
        && context.environment() == Environment.SANDBOX
        && sandboxEntity.equals(context.platformEntityId())
        && context.permissions().contains(Permissions.Platform.RECONCILIATION_READ);
  }

  public Result diagnose(ExecutionContext context, Subject subject, UUID subjectId) {
    if (!available(context)) throw new AccessDeniedException("Sandbox diagnosis unavailable");
    if (!capacity.tryAcquire()) return new Result(null, Outcome.BUSY, null, null);
    try {
      var id = UUID.randomUUID();
      var storedFacts =
          transactions.write(
              context,
              () ->
                  jdbc.queryForObject(
                      "SELECT start_sandbox_diagnostic(?,?,?,?,?)::text",
                      String.class,
                      id,
                      subject.name(),
                      subjectId,
                      model.name(),
                      POLICY_VERSION));
      if (storedFacts == null) return new Result(null, Outcome.UNAVAILABLE, null, null);

      var facts = (ObjectNode) JSON.readTree(storedFacts);
      facts.remove("revision");
      facts.remove("attemptRevision");
      var options = allowedProposals(subject, facts);
      var decision = infer(facts, options);
      var outcome =
          transactions.write(
              context,
              () ->
                  jdbc.queryForObject(
                      "SELECT finish_sandbox_diagnostic(?,?,?)",
                      String.class,
                      id,
                      decision.outcome().name(),
                      decision.proposal() == null ? null : decision.proposal().name()));
      if (outcome == null) throw new IllegalStateException("Diagnostic run could not be finalized");
      var finalOutcome = Outcome.valueOf(outcome);
      return new Result(
          id,
          finalOutcome,
          finalOutcome == Outcome.PROPOSED ? decision.proposal() : null,
          finalOutcome == Outcome.PROPOSED
              ? facts.path(subject == Subject.PAYMENT ? "state" : "code").asString()
              : null);
    } finally {
      capacity.release();
    }
  }

  static Set<Proposal> allowedProposals(Subject subject, JsonNode facts) {
    var options = EnumSet.of(Proposal.REVIEW_EVIDENCE);
    if (subject == Subject.PAYMENT) {
      switch (facts.path("state").asString()) {
        case "UNKNOWN", "PENDING" -> options.add(Proposal.CHECK_EXISTING_ATTEMPT);
        case "CUSTOMER_ACTION" -> options.add(Proposal.WAIT_FOR_CUSTOMER);
        default -> {}
      }
      switch (facts.path("accountingStatus").asString()) {
        case "EXCEPTION", "POSTING_REQUIRED" -> options.add(Proposal.REVIEW_ACCOUNTING);
        default -> {}
      }
    } else if (!"RESOLVED".equals(facts.path("state").asString())) {
      switch (facts.path("code").asString()) {
        case "FUNDING_MISSING", "UNPOSTED_SUCCESS", "FEE_NET_MISMATCH" ->
            options.add(Proposal.REVIEW_ACCOUNTING);
        default -> {}
      }
    }
    return options;
  }

  private Decision infer(JsonNode facts, Set<Proposal> options) {
    try {
      var action = model.choose(facts, Set.copyOf(options));
      return options.stream()
          .filter(proposal -> proposal.name().equals(action))
          .findFirst()
          .map(proposal -> new Decision(Outcome.PROPOSED, proposal))
          .orElseGet(() -> new Decision(Outcome.INVALID_MODEL_RESPONSE, null));
    } catch (DiagnosticModel.InvalidResponse invalid) {
      return new Decision(Outcome.INVALID_MODEL_RESPONSE, null);
    } catch (DiagnosticModel.Unavailable unavailable) {
      return new Decision(Outcome.MODEL_UNAVAILABLE, null);
    }
  }

  private record Decision(Outcome outcome, Proposal proposal) {}
}
