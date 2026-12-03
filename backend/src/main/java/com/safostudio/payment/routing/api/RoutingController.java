package com.safostudio.payment.routing.api;

import com.safostudio.payment.routing.repository.RoutingRuleRepository;
import com.safostudio.payment.routing.service.RoutingService;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import java.math.BigDecimal;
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
        () -> {
          if (amount == null || !amount.matches("[0-9]{1,15}(\\.[0-9]{1,4})?"))
            throw BusinessException.validationError("Invalid routing amount");
          return routing.preview(method, currency, new BigDecimal(amount));
        });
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
}
