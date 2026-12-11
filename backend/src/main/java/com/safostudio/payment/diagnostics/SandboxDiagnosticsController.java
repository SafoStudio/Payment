package com.safostudio.payment.diagnostics;

import com.safostudio.payment.shared.security.ExecutionContext;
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
public class SandboxDiagnosticsController {
  private final SandboxDiagnostics diagnostics;

  @QueryMapping
  public boolean sandboxDiagnosticsAvailable(@ContextValue ExecutionContext executionContext) {
    return diagnostics.available(executionContext);
  }

  @MutationMapping
  public SandboxDiagnostics.Result diagnoseSandboxOperation(
      @Argument SandboxDiagnostics.Subject subject,
      @Argument UUID subjectId,
      @ContextValue ExecutionContext executionContext) {
    return diagnostics.diagnose(executionContext, subject, subjectId);
  }
}
