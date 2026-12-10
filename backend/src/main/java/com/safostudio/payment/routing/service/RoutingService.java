package com.safostudio.payment.routing.service;

import com.safostudio.payment.ledger.audit.service.AuditLogService;
import com.safostudio.payment.organization.service.OrganizationAuthorization;
import com.safostudio.payment.provider.service.ProviderService;
import com.safostudio.payment.routing.repository.RoutingReadRepository;
import com.safostudio.payment.routing.repository.RoutingRuleRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class RoutingService {
  private final RoutingRuleRepository repository;
  private final RoutingReadRepository reads;
  private final ProviderService providers;
  private final AuditLogService audit;
  private final OrganizationAuthorization authorization;
  private final ExecutionTransactions transactions;

  public List<RoutingRuleRepository.Rule> list(String method, String currency) {
    ProviderService.validatePair(method, currency);
    return tenant(
        Permissions.Organization.ROUTING_READ, false, () -> repository.list(method, currency));
  }

  public UUID create(UUID binding, String method, String currency, int priority) {
    return tenant(
        Permissions.Organization.ROUTING_WRITE,
        true,
        () -> {
          ProviderService.validatePair(method, currency);
          if (priority < 0) throw BusinessException.validationError("Invalid routing priority");
          // Disabled drafts may reference a pending own connection; selection always rechecks
          // eligibility.
          if (providers.connections().stream().noneMatch(b -> b.id().equals(binding)))
            throw BusinessException.validationError("Binding unavailable");
          UUID id = repository.insert(binding, method, currency, priority);
          audit.recordAction(id, "ROUTING_RULE_CREATED");
          return id;
        });
  }

  public boolean update(UUID id, long version, int priority, boolean enabled) {
    return tenant(
        Permissions.Organization.ROUTING_WRITE,
        true,
        () -> {
          if (priority < 0 || !repository.update(id, version, priority, enabled))
            throw BusinessException.validationError("Rule unavailable or version changed");
          audit.recordAction(id, "ROUTING_RULE_UPDATED");
          return true;
        });
  }

  public boolean delete(UUID id, long version) {
    return tenant(
        Permissions.Organization.ROUTING_WRITE,
        true,
        () -> {
          if (!repository.delete(id, version))
            throw BusinessException.validationError("Rule unavailable or version changed");
          audit.recordAction(id, "ROUTING_RULE_DELETED");
          return true;
        });
  }

  public record Decision(UUID ruleId, UUID bindingId, int priority, String ruleVersion) {}

  public RoutingReadRepository.Explanation paymentRouting(UUID paymentId) {
    return tenant(
        Permissions.Organization.PAYMENT_READ,
        false,
        () -> reads.payment(paymentId).orElse(null));
  }

  public List<RoutingReadRepository.Metrics> metrics() {
    return tenant(Permissions.Organization.ROUTING_READ, false, reads::metrics);
  }

  /** Preview only. No provider invocation and no financial API is reopened. */
  public Decision preview(String method, String currency, BigDecimal amount) {
    return tenant(
        Permissions.Organization.ROUTING_READ,
        false,
        () -> {
          ProviderService.validatePair(method, currency);
          new Money(amount, currency).positive();
          for (var rule : repository.list(method, currency)) {
            if (!rule.enabled()) continue;
            var selection =
                providers.findEligible(rule.bindingId(), "SALE", method, currency, amount);
            if (selection.isPresent())
              return new Decision(
                  rule.id(),
                  selection.orElseThrow().bindingId(),
                  rule.priority(),
                  Long.toString(rule.version()));
          }
          throw BusinessException.validationError("No eligible organization binding");
        });
  }

  private <T> T tenant(String permission, boolean write, Supplier<T> action) {
    var c = ExecutionContexts.require();
    Supplier<T> guarded =
        () -> {
          authorization.require(c, c.organizationId(), permission, write);
          return action.get();
        };
    return write ? transactions.write(c, guarded) : transactions.read(c, guarded);
  }
}
