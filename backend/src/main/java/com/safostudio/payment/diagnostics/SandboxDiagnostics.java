package com.safostudio.payment.diagnostics;

import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Actor;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContext.Scope;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class SandboxDiagnostics {
  private static final String POLICY_VERSION = "operator-investigation-v2";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(SandboxDiagnostics.class);
  private final Semaphore capacity = new Semaphore(1);
  private final JdbcTemplate jdbc;
  private final ExecutionTransactions transactions;
  private final DiagnosticModel model;
  private final MeterRegistry metrics;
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

  public enum Finding {
    UNCONFIRMED_TIMEOUT,
    EXPIRED_CHECKOUT,
    CAPTURE_NOT_POSTED,
    RECONCILIATION_GAP,
    REVIEW_REQUIRED
  }

  public enum Source {
    MODEL,
    RULES
  }

  public record Observation(String outcome, String at, String errorCode) {}

  public record Attempt(int number, String state, String action, List<Observation> observations) {}

  public record Settlement(
      String reportState,
      String localAmount,
      String localCurrency,
      String reportedAmount,
      String reportedCurrency) {}

  public record Evidence(
      String state,
      String accountingStatus,
      Boolean reviewRequired,
      Boolean capturePosted,
      String errorCode,
      String category,
      String code,
      String severity,
      Settlement settlement,
      List<Attempt> attempts) {
    public Evidence {
      attempts = attempts == null ? List.of() : List.copyOf(attempts);
    }
  }

  public record Result(
      UUID runId,
      Outcome outcome,
      Proposal proposal,
      Source source,
      Finding finding,
      Evidence evidence) {}

  SandboxDiagnostics(
      JdbcTemplate jdbc,
      ExecutionTransactions transactions,
      DiagnosticModel model,
      MeterRegistry metrics,
      @Value("${payment.diagnostics.sandbox-entity:}") String sandboxEntity) {
    this.jdbc = jdbc;
    this.transactions = transactions;
    this.model = model;
    this.metrics = metrics;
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
    long started = System.nanoTime();
    if (!capacity.tryAcquire()) return withoutEvidence(null, Outcome.BUSY, started, context);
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
      if (storedFacts == null) return withoutEvidence(null, Outcome.UNAVAILABLE, started, context);

      var facts = (ObjectNode) JSON.readTree(storedFacts);
      facts.remove("revision");
      facts.remove("attemptRevision");
      var finding = assess(subject, facts);
      var evidence = JSON.treeToValue(facts, Evidence.class);
      var options = allowedProposals(subject, facts);
      var decision = infer(facts, options);
      var fallback = decision.proposal() == null ? fallbackFor(finding, options) : null;
      var outcome =
          transactions.write(
              context,
              () ->
                  jdbc.queryForObject(
                      "SELECT finish_sandbox_diagnostic(?,?,?,?,?)",
                      String.class,
                      id,
                      decision.outcome().name(),
                      decision.proposal() == null ? null : decision.proposal().name(),
                      finding.name(),
                      fallback == null ? null : fallback.name()));
      if (outcome == null) throw new IllegalStateException("Diagnostic run could not be finalized");
      var finalOutcome = Outcome.valueOf(outcome);
      if (finalOutcome == Outcome.STALE_EVIDENCE)
        return withoutEvidence(id, finalOutcome, started, context);
      var result =
          new Result(
              id,
              finalOutcome,
              fallback == null ? decision.proposal() : fallback,
              fallback == null ? Source.MODEL : Source.RULES,
              finding,
              evidence);
      return observe(result, started, context.correlationId());
    } finally {
      capacity.release();
    }
  }

  private Result withoutEvidence(UUID id, Outcome outcome, long started, ExecutionContext context) {
    return observe(
        new Result(id, outcome, null, null, null, null), started, context.correlationId());
  }

  private Result observe(Result result, long started, String correlationId) {
    var duration = Duration.ofNanos(System.nanoTime() - started);
    metrics
        .timer("payment.diagnostics.duration", "outcome", result.outcome().name())
        .record(duration);
    if (result.runId() != null) {
      LOG.atInfo()
          .addKeyValue("diagnosticRunId", result.runId())
          .addKeyValue("correlationId", correlationId)
          .addKeyValue("outcome", result.outcome())
          .addKeyValue("diagnosisSource", result.source())
          .addKeyValue("durationMs", duration.toMillis())
          .log("Sandbox payment diagnosis completed");
    }
    return result;
  }

  static Finding assess(Subject subject, JsonNode facts) {
    var state = facts.path("state").asString();
    if (subject == Subject.RECONCILIATION_CASE)
      return "RESOLVED".equals(state) ? Finding.REVIEW_REQUIRED : Finding.RECONCILIATION_GAP;
    var error = facts.path("errorCode").asString("");
    if ("FAILED".equals(state) && "MOCK_CHECKOUT_EXPIRED".equals(error))
      return Finding.EXPIRED_CHECKOUT;
    if ("SUCCEEDED".equals(state)
        && facts.path("capturePosted").isBoolean()
        && !facts.path("capturePosted").asBoolean()
        && Set.of("EXCEPTION", "POSTING_REQUIRED")
            .contains(facts.path("accountingStatus").asString())) return Finding.CAPTURE_NOT_POSTED;
    if (Set.of("UNKNOWN", "PENDING").contains(state)
        && (isTimeout(error) || lastAttemptTimedOut(facts.path("attempts"))))
      return Finding.UNCONFIRMED_TIMEOUT;
    return Finding.REVIEW_REQUIRED;
  }

  private static boolean lastAttemptTimedOut(JsonNode attempts) {
    if (attempts.isEmpty()) return false;
    for (var observation : attempts.path(attempts.size() - 1).path("observations")) {
      if (isTimeout(observation.path("errorCode").asString(""))) return true;
    }
    return false;
  }

  private static boolean isTimeout(String errorCode) {
    return "PROVIDER_HTTP_TIMEOUT".equals(errorCode) || "MOCK_RESPONSE_LOST".equals(errorCode);
  }

  static Proposal fallbackFor(Finding finding, Set<Proposal> options) {
    return switch (finding) {
      case CAPTURE_NOT_POSTED -> Proposal.REVIEW_ACCOUNTING;
      case UNCONFIRMED_TIMEOUT -> Proposal.CHECK_EXISTING_ATTEMPT;
      case EXPIRED_CHECKOUT -> Proposal.REVIEW_EVIDENCE;
      case RECONCILIATION_GAP, REVIEW_REQUIRED -> {
        if (options.contains(Proposal.REVIEW_ACCOUNTING)) yield Proposal.REVIEW_ACCOUNTING;
        if (options.contains(Proposal.CHECK_EXISTING_ATTEMPT))
          yield Proposal.CHECK_EXISTING_ATTEMPT;
        if (options.contains(Proposal.WAIT_FOR_CUSTOMER)) yield Proposal.WAIT_FOR_CUSTOMER;
        yield Proposal.REVIEW_EVIDENCE;
      }
    };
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
