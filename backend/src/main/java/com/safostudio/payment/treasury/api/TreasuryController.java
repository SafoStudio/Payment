package com.safostudio.payment.treasury.api;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.treasury.repository.TreasuryRepository;
import com.safostudio.payment.treasury.service.TreasuryService;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.ContextValue;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

@Controller
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class TreasuryController {
  private final TreasuryService treasury;

  @MutationMapping
  public UUID requestSettlementImport(
      @Argument UUID accountId,
      @Argument String from,
      @Argument String until,
      @Argument UUID reference,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext,
        () ->
            treasury.requestImport(accountId, parseInstant(from), parseInstant(until), reference));
  }

  private static Instant parseInstant(String timestamp) {
    try {
      var instant = Instant.parse(timestamp);
      // The import protocol uses epoch milliseconds.
      instant.toEpochMilli();
      return instant;
    } catch (DateTimeException | ArithmeticException invalid) {
      throw BusinessException.validationError(
          "Expected an ISO-8601 instant within epoch millisecond range");
    }
  }

  @QueryMapping
  public List<TreasuryRepository.Position> treasuryPosition(
      @Argument UUID reportId, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> treasury.positions(reportId));
  }

  public record PayoutRequestInput(
      UUID bindingId,
      UUID destinationId,
      String amount,
      String currency,
      String requestReference,
      String reason) {}

  @QueryMapping
  public TreasuryService.Page treasuryEntries(
      @Argument TreasuryRepository.Resource resource,
      @Argument String after,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> treasury.entries(resource, after));
  }

  @QueryMapping
  public List<TreasuryRepository.Batch> settlementBatches(
      @Argument UUID reportId, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> treasury.batches(reportId));
  }

  @MutationMapping
  public UUID requestPayoutDestination(
      @Argument UUID bindingId,
      @Argument String beneficiaryReference,
      @Argument String currency,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> treasury.destination(bindingId, beneficiaryReference, currency));
  }

  @MutationMapping
  public UUID reviewPayoutDestination(
      @Argument UUID id,
      @Argument String version,
      @Argument String verificationReference,
      @Argument boolean revoke,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext,
        () ->
            treasury.reviewDestination(id, Long.parseLong(version), verificationReference, revoke));
  }

  @MutationMapping
  public UUID requestPayout(
      @Argument PayoutRequestInput input, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext,
        () ->
            treasury.request(
                input.bindingId(),
                input.destinationId(),
                input.amount(),
                input.currency(),
                input.requestReference(),
                input.reason()));
  }

  @MutationMapping
  public boolean cancelPayout(@Argument UUID id, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> treasury.cancel(id));
  }

  @MutationMapping
  public UUID approvePayout(
      @Argument UUID id,
      @Argument String payloadHash,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> treasury.approve(id, payloadHash));
  }

  @MutationMapping
  public UUID approveSettlementReport(
      @Argument UUID id, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> treasury.approveReport(id));
  }

  @MutationMapping
  public UUID reviewReconciliationCase(
      @Argument UUID id,
      @Argument String version,
      @Argument String reason,
      @Argument boolean repair,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> treasury.review(id, Long.parseLong(version), reason, repair));
  }

  @MutationMapping
  public UUID placeTreasuryHold(
      @Argument UUID organizationId,
      @Argument UUID bindingId,
      @Argument String amount,
      @Argument String currency,
      @Argument String reason,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> treasury.hold(organizationId, bindingId, amount, currency, reason));
  }

  @MutationMapping
  public UUID releaseTreasuryHold(
      @Argument UUID id, @Argument String reason, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> treasury.release(id, reason));
  }

  @MutationMapping
  public UUID requestTreasuryRecovery(
      @Argument UUID refundId,
      @Argument UUID repaymentBindingId,
      @Argument String repaymentAmount,
      @Argument String requestReference,
      @Argument String reason,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext,
        () ->
            treasury.recovery(
                refundId, repaymentBindingId, repaymentAmount, requestReference, reason));
  }

  @MutationMapping
  public UUID approveTreasuryRecovery(
      @Argument UUID id, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> treasury.approveRecovery(id));
  }
}
