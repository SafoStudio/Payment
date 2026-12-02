package com.safostudio.payment.shared.security;

import graphql.execution.instrumentation.InstrumentationState;
import graphql.execution.instrumentation.SimplePerformantInstrumentation;
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters;
import graphql.schema.DataFetcher;
import org.springframework.stereotype.Component;

/** Each fetch captures the immutable request context. Async work uses explicit propagation. */
@Component
public class ExecutionContextInstrumentation extends SimplePerformantInstrumentation {
  @Override
  public DataFetcher<?> instrumentDataFetcher(
      DataFetcher<?> fetcher,
      InstrumentationFieldFetchParameters parameters,
      InstrumentationState state) {
    return environment -> {
      ExecutionContext context = environment.getGraphQlContext().get("executionContext");
      if (context == null) return fetcher.get(environment);
      return ExecutionContexts.callChecked(context, () -> fetcher.get(environment));
    };
  }
}
