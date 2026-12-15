package com.safostudio.payment.routing.service;

import com.safostudio.payment.ledger.audit.service.AuditLogService;
import com.safostudio.payment.organization.service.OrganizationAuthorization;
import com.safostudio.payment.provider.adapter.ProviderAdapterRegistry;
import com.safostudio.payment.provider.service.ProviderService;
import com.safostudio.payment.routing.repository.RoutingReadRepository;
import com.safostudio.payment.routing.repository.RoutingRevisionRepository;
import com.safostudio.payment.routing.repository.RoutingRuleRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class RoutingService {
  private final RoutingRuleRepository repository;
  private final RoutingReadRepository reads;
  private final RoutingRevisionRepository revisions;
  private final ProviderService providers;
  private final ProviderAdapterRegistry adapters;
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
          if (providers.connection(binding).isEmpty())
            throw BusinessException.validationError("Binding unavailable");
          UUID id;
          try {
            id = repository.insert(binding, method, currency, priority);
          } catch (DuplicateKeyException duplicate) {
            throw BusinessException.validationError("Routing rule already exists");
          }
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

  public UUID saveDraft(List<RoutingRevisionRepository.Edit> edits) {
    return tenant(
        Permissions.Organization.ROUTING_WRITE,
        true,
        () -> {
          if (edits == null || edits.isEmpty() || edits.size() > 200)
            throw BusinessException.validationError("Provide between 1 and 200 routing rule edits");
          UUID id = revisions.save(edits);
          if (id == null)
            throw BusinessException.validationError("Invalid or unchanged routing draft");
          audit.recordAction(id, "ROUTING_DRAFT_SAVED");
          return id;
        });
  }

  public UUID applyRevision(UUID revision, boolean undo) {
    return tenant(
        Permissions.Organization.ROUTING_WRITE,
        true,
        () -> {
          UUID id = revisions.apply(revision, undo);
          if (id == null)
            throw BusinessException.validationError(
                "Revision unavailable or configuration changed");
          audit.recordAction(
              id, undo ? "ROUTING_REVISION_ROLLED_BACK" : "ROUTING_REVISION_PUBLISHED");
          return id;
        });
  }

  public List<RoutingRevisionRepository.Revision> history() {
    return tenant(Permissions.Organization.ROUTING_READ, false, revisions::history);
  }

  public record ProviderShare(String adapter, long beforeCount, long afterCount) {}

  public record Simulation(
      int sampled,
      long changed,
      long lostRoute,
      long withoutRoute,
      List<ProviderShare> providers,
      List<RoutingRevisionRepository.Choice> payments) {}

  public Simulation simulate(UUID revision, int size) {
    return tenant(
        Permissions.Organization.ROUTING_READ,
        false,
        () -> {
          var context = ExecutionContexts.require();
          authorization.require(
              context, context.organizationId(), Permissions.Organization.PAYMENT_READ, false);
          if (size < 1 || size > 200 || !revisions.exists(revision))
            throw BusinessException.validationError("Invalid routing simulation");
          var choices = revisions.simulate(revision, size);
          var providers =
              choices.stream()
                  .flatMap(c -> Stream.of(c.beforeAdapter(), c.afterAdapter()))
                  .filter(Objects::nonNull)
                  .distinct()
                  .sorted()
                  .map(
                      adapter ->
                          new ProviderShare(
                              adapter,
                              choices.stream()
                                  .filter(c -> adapter.equals(c.beforeAdapter()))
                                  .count(),
                              choices.stream()
                                  .filter(c -> adapter.equals(c.afterAdapter()))
                                  .count()))
                  .toList();
          return new Simulation(
              choices.size(),
              choices.stream()
                  .filter(c -> !Objects.equals(c.beforeBinding(), c.afterBinding()))
                  .count(),
              choices.stream()
                  .filter(c -> c.beforeBinding() != null && c.afterBinding() == null)
                  .count(),
              choices.stream().filter(c -> c.afterBinding() == null).count(),
              providers,
              choices);
        });
  }

  public record Decision(UUID ruleId, UUID bindingId, int priority, String ruleVersion) {}

  public RoutingReadRepository.Explanation paymentRouting(UUID paymentId) {
    return tenant(
        Permissions.Organization.PAYMENT_READ, false, () -> reads.payment(paymentId).orElse(null));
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
          var value = new Money(amount, currency).positive().amount();
          var environment = ExecutionContexts.require().environment();
          var supported =
              adapters.adapterKeys().stream()
                  .filter(key -> adapters.get(key).supports(environment, "SALE", method, currency))
                  .toList();
          var rule =
              repository
                  .firstEligibleSale(method, currency, value, supported)
                  .orElseThrow(
                      () -> BusinessException.validationError("No eligible organization binding"));
          return new Decision(
              rule.id(), rule.bindingId(), rule.priority(), Long.toString(rule.version()));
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
