package com.safostudio.payment.organization.api;

import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.util.UUID;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * Untrusted selection only. OrganizationService validates membership before installing SQL scope.
 */
@Component
public class OrganizationGraphQlContext implements WebGraphQlInterceptor {
  @Override
  public Mono<WebGraphQlResponse> intercept(WebGraphQlRequest request, Chain chain) {
    String selected = request.getHeaders().getFirst("X-Organization-Id");
    String environment = request.getHeaders().getFirst("X-Environment");
    UUID id;
    Environment env;
    try {
      id = selected == null ? null : UUID.fromString(selected);
      env = environment == null ? Environment.SANDBOX : Environment.valueOf(environment);
      if (env != Environment.SANDBOX)
        throw new IllegalArgumentException("LIVE onboarding is unavailable");
    } catch (IllegalArgumentException invalid) {
      return Mono.error(
          new org.springframework.web.server.ResponseStatusException(
              org.springframework.http.HttpStatus.BAD_REQUEST,
              "Invalid organization or environment selection"));
    }
    request.configureExecutionInput(
        (input, builder) ->
            builder
                .graphQLContext(
                    context -> {
                      if (id != null) context.put("organizationId", id);
                      context.put("environment", env);
                    })
                .build());
    return chain.next(request);
  }
}
