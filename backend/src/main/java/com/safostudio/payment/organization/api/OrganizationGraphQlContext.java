package com.safostudio.payment.organization.api;

import com.safostudio.payment.organization.service.OrganizationAuthorization;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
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
          "createRoutingRule",
          "updateRoutingRule",
          "deleteRoutingRule",
          "previewRouting");
  private static final Set<String> PROVIDER_PLATFORM =
      Set.of(
          "platformProviderCatalog",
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

  @Override
  public Mono<WebGraphQlResponse> intercept(WebGraphQlRequest request, Chain chain) {
    UUID org;
    Environment environment;
    try {
      String selected = singleHeader(request, "X-Organization-Id");
      String env = singleHeader(request, "X-Environment");
      org = selected == null ? null : UUID.fromString(selected);
      if (selected != null && !org.toString().equalsIgnoreCase(selected))
        throw new IllegalArgumentException();
      environment = env == null ? Environment.SANDBOX : Environment.valueOf(env);
      if (environment != Environment.SANDBOX && org != null) throw new IllegalArgumentException();
    } catch (IllegalArgumentException invalid) {
      return Mono.error(
          new ResponseStatusException(
              HttpStatus.BAD_REQUEST, "Invalid organization or environment selection"));
    }
    Set<String> fields;
    try {
      fields = rootFields(request);
    } catch (InvalidSyntaxException invalid) {
      return chain.next(request);
    }
    boolean tenant =
        fields.stream()
            .anyMatch(
                f ->
                    TENANT.contains(f)
                        || PROVIDER_TENANT.contains(f)
                        || WORKSPACE_TENANT.contains(f));
    boolean identity = fields.stream().anyMatch(IDENTITY::contains);
    boolean platform = fields.stream().anyMatch(PLATFORM::contains);
    boolean providerPlatform = fields.stream().anyMatch(PROVIDER_PLATFORM::contains);
    // The shared list uses the header-selected scope; SQL still enforces each resource's RLS.
    if (fields.contains("treasuryEntries")) {
      if (org == null) providerPlatform = true;
      else tenant = true;
    }
    platform = platform || providerPlatform;
    if (tenant && org == null
        || org != null && (identity || platform)
        || tenant && (identity || platform)
        || platform && identity
        || providerPlatform && fields.stream().anyMatch(PLATFORM::contains)) return denied(request);
    try {
      ExecutionContext context =
          providerPlatform
              ? authorization.resolvePlatformData(environment, UUID.randomUUID().toString())
              : authorization.resolve(org, environment, platform, UUID.randomUUID().toString());
      request.configureExecutionInput(
          (input, builder) ->
              builder
                  .graphQLContext(
                      c -> {
                        c.put("executionContext", context);
                      })
                  .build());
    } catch (com.safostudio.payment.shared.exception.BusinessException invalid) {
      return failure(
          request, invalid.getMessage(), invalid.getCode().name(), ErrorType.BAD_REQUEST);
    } catch (AccessDeniedException denied) {
      return denied(request);
    }
    return chain.next(request);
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
    var fields = new HashSet<String>();
    collect(selected.get().getSelectionSet(), fragments, new HashSet<>(), fields);
    return fields;
  }

  private static void collect(
      SelectionSet selection,
      Map<String, FragmentDefinition> fragments,
      Set<String> visited,
      Set<String> fields) {
    for (var item : selection.getSelections()) {
      if (item instanceof Field field) fields.add(field.getName());
      else if (item instanceof InlineFragment inline)
        collect(inline.getSelectionSet(), fragments, visited, fields);
      else if (item instanceof FragmentSpread spread && visited.add(spread.getName())) {
        var fragment = fragments.get(spread.getName());
        if (fragment != null) collect(fragment.getSelectionSet(), fragments, visited, fields);
      }
    }
  }
}
