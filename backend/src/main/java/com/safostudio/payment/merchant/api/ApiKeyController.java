package com.safostudio.payment.merchant.api;

import com.safostudio.payment.merchant.service.ApiKeys;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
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
public class ApiKeyController {
  private final ApiKeys keys;

  @QueryMapping
  public ApiKeys.Page organizationApiKeys(
      @Argument String after, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> keys.page(after));
  }

  @MutationMapping
  public ApiKeys.Issued issueOrganizationApiKey(
      @Argument String label,
      @Argument List<String> scopes,
      @Argument String expiresAt,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(
        executionContext, () -> keys.issue(label, scopes, instant(expiresAt)));
  }

  @MutationMapping
  public ApiKeys.Issued rotateOrganizationApiKey(
      @Argument UUID id,
      @Argument String expiresAt,
      @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> keys.rotate(id, instant(expiresAt)));
  }

  @MutationMapping
  public boolean revokeOrganizationApiKey(
      @Argument UUID id, @ContextValue ExecutionContext executionContext) {
    return ExecutionContexts.call(executionContext, () -> keys.revoke(id));
  }

  private static Instant instant(String value) {
    try {
      return Instant.parse(value);
    } catch (RuntimeException invalid) {
      throw BusinessException.validationError("Invalid API key expiry");
    }
  }
}
