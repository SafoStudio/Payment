package com.safostudio.payment.organization.api;

import com.safostudio.payment.organization.service.OrganizationAuthorization;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.RequestCorrelation;
import graphql.ExecutionResult;
import graphql.GraphqlErrorBuilder;
import graphql.language.Field;
import graphql.language.FragmentDefinition;
import graphql.language.FragmentSpread;
import graphql.language.InlineFragment;
import graphql.language.OperationDefinition;
import graphql.language.SelectionSet;
import graphql.parser.InvalidSyntaxException;
import graphql.parser.Parser;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NullMarked;
import org.springframework.graphql.execution.ErrorType;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.graphql.support.DefaultExecutionGraphQlResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

/** Resolves one trusted scope for the entire selected operation before any root field executes. */
@Component
@RequiredArgsConstructor
public class OrganizationGraphQlContext implements WebGraphQlInterceptor {
  private static final int MAX_ROOT_FIELDS = 16;
  private static final int MAX_EXPANDED_SELECTIONS = 500;
  private static final int MAX_FIELD_DEPTH = 12;
  private static final int MAX_SELECTION_NESTING = 48;

  private static final Set<String> TENANT =
      Set.of(
          "currentOrganization",
          "organizationMembers",
          "organizationInvitations",
          "inviteOrganizationMember",
          "revokeOrganizationInvitation",
          "updateOrganizationMember",
          "transferOrganizationOwnership");
  private static final Set<String> WORKSPACE_TENANT =
      Set.of(
          "organizationAccounts",
          "requestPayoutDestination",
          "requestPayout",
          "cancelPayout",
          "requestTreasuryRecovery",
          "organizationApiKeys",
          "merchantWebhookEndpoints",
          "merchantWebhookDeliveries",
          "merchantWebhookAttempts",
          "createMerchantWebhook",
          "configureMerchantWebhook",
          "rotateMerchantWebhook",
          "replayMerchantWebhook",
          "issueOrganizationApiKey",
          "rotateOrganizationApiKey",
          "revokeOrganizationApiKey",
          "organizationBalances",
          "organizationStatement",
          "organizationFeeAgreements",
          "organizationAudit",
          "grantPaymentSupport",
          "revokePaymentSupport",
          "paymentSupportGrants",
          "organizationNotifications",
          "markOrganizationNotificationRead");
  private static final Set<String> PROVIDER_TENANT =
      Set.of(
          "providerCatalog",
          "providerConnections",
          "providerConnectionCapabilities",
          "providerConnectionRequests",
          "requestProviderConnection",
          "routingRules",
          "paymentRouting",
          "routingMetrics",
          "createRoutingRule",
          "updateRoutingRule",
          "deleteRoutingRule",
          "previewRouting");
  private static final Set<String> PROVIDER_PLATFORM =
      Set.of(
          "platformProviderCatalog",
          "operationalPaymentTimeline",
          "sandboxDiagnosticsAvailable",
          "diagnoseSandboxOperation",
          "setOrganizationSalesHold",
          "organizationSalesHold",
          "settlementBatches",
          "treasuryPosition",
          "requestSettlementImport",
          "reviewPayoutDestination",
          "approvePayout",
          "approveSettlementReport",
          "reviewReconciliationCase",
          "placeTreasuryHold",
          "releaseTreasuryHold",
          "approveTreasuryRecovery",
          "createProviderCatalogEntry",
          "platformProviderAccounts",
          "createPlatformProviderAccount",
          "updatePlatformProviderAccount",
          "setPlatformProviderCapability",
          "platformProviderCapabilities",
          "platformConnectionRequests",
          "bindProviderConnection",
          "platformProviderBindings",
          "platformMerchantProviderCapabilities",
          "reviewProviderBinding",
          "setMerchantProviderCapability",
          "providerSecretMetadata",
          "rotateProviderSecret",
          "revokeProviderSecret",
          "reencryptProviderSecrets");
  private static final Set<String> IDENTITY =
      Set.of("createOrganization", "acceptOrganizationInvitation", "myOrganizations", "updateMe");
  private static final Set<String> PLATFORM =
      Set.of(
          "user",
          "userByEmail",
          "users",
          "activeUsers",
          "usersByPlatformRole",
          "createUser",
          "updateUser",
          "blockUser",
          "activateUser",
          "deleteUser");
  private final OrganizationAuthorization authorization;

  private record ScopeSelection(
      boolean tenant, boolean identity, boolean platform, boolean providerPlatform) {}

  @Override
  @NullMarked
  public Mono<WebGraphQlResponse> intercept(WebGraphQlRequest request, Chain chain) {
    SelectionHeader selection;
    try {
      selection = selectionHeader(request);
    } catch (IllegalArgumentException invalid) {
      return Mono.error(
          new ResponseStatusException(
              HttpStatus.BAD_REQUEST, "Invalid organization or environment selection"));
    }
    Set<String> fields;
    try {
      fields = rootFields(request);
    } catch (QueryLimitExceeded limit) {
      return failure(request, limit.getMessage(), "QUERY_LIMIT_EXCEEDED", ErrorType.BAD_REQUEST);
    } catch (InvalidSyntaxException invalid) {
      return chain.next(request);
    }
    ScopeSelection scope = classify(fields, selection.organizationId());
    if (invalidScope(scope, selection.organizationId() != null, fields)) return denied(request);
    return configureContext(request, chain, selection, scope);
  }

  private record SelectionHeader(UUID organizationId, Environment environment) {}

  private static SelectionHeader selectionHeader(WebGraphQlRequest request) {
    String selected = singleHeader(request, "X-Organization-Id");
    String env = singleHeader(request, "X-Environment");
    UUID org = selected == null ? null : UUID.fromString(selected);
    if (selected != null && !org.toString().equalsIgnoreCase(selected))
      throw new IllegalArgumentException();
    Environment environment = env == null ? Environment.SANDBOX : Environment.valueOf(env);
    if (environment != Environment.SANDBOX && org != null) throw new IllegalArgumentException();
    return new SelectionHeader(org, environment);
  }

  private Mono<WebGraphQlResponse> configureContext(
      WebGraphQlRequest request, Chain chain, SelectionHeader selection, ScopeSelection scope) {
    try {
      ExecutionContext context =
          scope.providerPlatform()
              ? authorization.resolvePlatformData(selection.environment(), RequestCorrelation.id())
              : authorization.resolve(
                  selection.organizationId(),
                  selection.environment(),
                  scope.platform(),
                  RequestCorrelation.id());
      request.configureExecutionInput(
          (input, builder) ->
              builder.graphQLContext(c -> c.put("executionContext", context)).build());
    } catch (com.safostudio.payment.shared.exception.BusinessException invalid) {
      return failure(
          request, invalid.getMessage(), invalid.getCode().name(), ErrorType.BAD_REQUEST);
    } catch (AccessDeniedException denied) {
      return denied(request);
    }
    return chain.next(request);
  }

  private static ScopeSelection classify(Set<String> fields, UUID organizationId) {
    boolean tenant =
        fields.stream()
            .anyMatch(
                field ->
                    TENANT.contains(field)
                        || PROVIDER_TENANT.contains(field)
                        || WORKSPACE_TENANT.contains(field));
    boolean identity = fields.stream().anyMatch(IDENTITY::contains);
    boolean platform = fields.stream().anyMatch(PLATFORM::contains);
    boolean providerPlatform = fields.stream().anyMatch(PROVIDER_PLATFORM::contains);
    // The shared list uses the header-selected scope; SQL still enforces each resource's RLS.
    if (fields.contains("treasuryEntries")) {
      if (organizationId == null) providerPlatform = true;
      else tenant = true;
    }
    return new ScopeSelection(tenant, identity, platform || providerPlatform, providerPlatform);
  }

  private static boolean invalidScope(
      ScopeSelection scope, boolean hasOrganization, Set<String> fields) {
    boolean platformIdentityConflict = scope.platform() && scope.identity();
    boolean providerPlatformConflict =
        scope.providerPlatform() && fields.stream().anyMatch(PLATFORM::contains);
    return scope.tenant() && !hasOrganization
        || hasOrganization && (scope.identity() || scope.platform())
        || platformIdentityConflict
        || providerPlatformConflict;
  }

  private static String singleHeader(WebGraphQlRequest request, String name) {
    var values = request.getHeaders().get(name);
    if (values == null) return null;
    if (values.size() != 1 || values.getFirst().isBlank()) throw new IllegalArgumentException();
    return values.getFirst();
  }

  private static Mono<WebGraphQlResponse> denied(WebGraphQlRequest request) {
    return failure(
        request, "Access denied: invalid execution scope", "ACCESS_DENIED", ErrorType.FORBIDDEN);
  }

  private static Mono<WebGraphQlResponse> failure(
      WebGraphQlRequest request, String message, String code, ErrorType type) {
    var error =
        GraphqlErrorBuilder.newError()
            .message(message)
            .errorType(type)
            .extensions(Map.of("code", code))
            .build();
    return Mono.just(
        new WebGraphQlResponse(
            new DefaultExecutionGraphQlResponse(
                request.toExecutionInput(),
                ExecutionResult.newExecutionResult().addError(error).build())));
  }

  private static Set<String> rootFields(WebGraphQlRequest request) {
    var document = Parser.parse(request.getDocument());
    var operations = document.getDefinitionsOfType(OperationDefinition.class);
    var selected =
        operations.stream()
            .filter(
                o ->
                    request.getOperationName() == null
                        ? operations.size() == 1
                        : request.getOperationName().equals(o.getName()))
            .findFirst();
    if (selected.isEmpty()) return Set.of();
    var fragments =
        document.getDefinitionsOfType(FragmentDefinition.class).stream()
            .collect(Collectors.toMap(FragmentDefinition::getName, f -> f, (a, b) -> a));
    var shape = new QueryShape(fragments);
    shape.visit(selected.get().getSelectionSet(), 1, 1);
    return shape.roots;
  }

  /**
   * Traverses the selected operation once for scope and work limits, including expanded aliases.
   */
  private static final class QueryShape {
    private final Map<String, FragmentDefinition> fragments;
    private final Set<String> roots = new HashSet<>();
    private final Set<String> activeFragments = new HashSet<>();
    private int selections;
    private int rootFields;

    QueryShape(Map<String, FragmentDefinition> fragments) {
      this.fragments = fragments;
    }

    void visit(SelectionSet selection, int depth, int nesting) {
      if (depth > MAX_FIELD_DEPTH || nesting > MAX_SELECTION_NESTING)
        throw new QueryLimitExceeded("GraphQL selection is too deep");
      for (var item : selection.getSelections()) {
        if (++selections > MAX_EXPANDED_SELECTIONS)
          throw new QueryLimitExceeded("GraphQL selection contains too many fields");
        if (item instanceof Field field) {
          if (depth == 1) {
            if (++rootFields > MAX_ROOT_FIELDS)
              throw new QueryLimitExceeded("GraphQL operation contains too many root fields");
            roots.add(field.getName());
          }
          if (field.getSelectionSet() != null)
            visit(field.getSelectionSet(), depth + 1, nesting + 1);
        } else if (item instanceof InlineFragment inline) {
          visit(inline.getSelectionSet(), depth, nesting + 1);
        } else if (item instanceof FragmentSpread spread) {
          var name = spread.getName();
          var fragment = fragments.get(name);
          if (fragment != null && activeFragments.add(name)) {
            visit(fragment.getSelectionSet(), depth, nesting + 1);
            activeFragments.remove(name);
          }
        }
      }
    }
  }

  private static final class QueryLimitExceeded extends RuntimeException {
    QueryLimitExceeded(String message) {
      super(message);
    }
  }
}
