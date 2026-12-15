package com.safostudio.payment.routing.api;

import com.safostudio.payment.routing.repository.RoutingReadRepository;
import com.safostudio.payment.routing.repository.RoutingRevisionRepository;
import com.safostudio.payment.routing.repository.RoutingRuleRepository;
import com.safostudio.payment.routing.service.RoutingService;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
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
public class RoutingController {
  private final RoutingService routing;

  @QueryMapping
  public List<RoutingRuleRepository.Rule> routingRules(
      @Argument String method,
      @Argument String currency,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> routing.list(method, currency));
  }

  @QueryMapping
  public RoutingService.Decision previewRouting(
      @Argument String method,
      @Argument String currency,
      @Argument String amount,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext,
        () -> routing.preview(method, currency, Money.parse(amount, currency).positive().amount()));
  }

  @QueryMapping
  public RoutingReadRepository.Explanation paymentRouting(
      @Argument UUID paymentId, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> routing.paymentRouting(paymentId));
  }

  @QueryMapping
  public List<RoutingReadRepository.Metrics> routingMetrics(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, routing::metrics);
  }

  @MutationMapping
  public UUID createRoutingRule(
      @Argument UUID bindingId,
      @Argument String method,
      @Argument String currency,
      @Argument int priority,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> routing.create(bindingId, method, currency, priority));
  }

  @MutationMapping
  public boolean updateRoutingRule(
      @Argument UUID id,
      @Argument long expectedVersion,
      @Argument int priority,
      @Argument boolean enabled,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> routing.update(id, expectedVersion, priority, enabled));
  }

  @MutationMapping
  public boolean deleteRoutingRule(
      @Argument UUID id,
      @Argument long expectedVersion,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> routing.delete(id, expectedVersion));
  }

  @QueryMapping
  public List<RoutingRevisionRepository.Revision> routingRevisions(
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, routing::history);
  }

  @QueryMapping
  public RoutingService.Simulation simulateRoutingRevision(
      @Argument UUID id,
      @Argument int sampleSize,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> routing.simulate(id, sampleSize));
  }

  @MutationMapping
  public UUID saveRoutingDraft(
      @Argument List<RoutingRevisionRepository.Edit> edits,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> routing.saveDraft(edits));
  }

  @MutationMapping
  public UUID publishRoutingDraft(
      @Argument UUID id, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> routing.applyRevision(id, false));
  }

  @MutationMapping
  public UUID rollbackRoutingRevision(
      @Argument UUID id, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> routing.applyRevision(id, true));
  }
}
