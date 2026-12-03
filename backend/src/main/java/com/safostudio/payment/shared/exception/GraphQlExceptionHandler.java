package com.safostudio.payment.shared.exception;

import graphql.GraphQLError;
import graphql.GraphqlErrorBuilder;
import graphql.schema.DataFetchingEnvironment;
import java.util.Map;
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter;
import org.springframework.graphql.execution.ErrorType;
import org.springframework.stereotype.Component;

@Component
public class GraphQlExceptionHandler extends DataFetcherExceptionResolverAdapter {

  @Override
  protected GraphQLError resolveToSingleError(Throwable ex, DataFetchingEnvironment env) {
    if (ex instanceof BusinessException be) {
      return GraphqlErrorBuilder.newError(env)
          .message(be.getMessage())
          .errorType(ErrorType.BAD_REQUEST)
          .extensions(Map.of("code", be.getCode().name()))
          .build();
    }
    if (ex instanceof org.springframework.web.server.ResponseStatusException status
        && status.getStatusCode().value() == 503) {
      return GraphqlErrorBuilder.newError(env)
          .message("Email delivery unavailable; retry the invitation later")
          .errorType(ErrorType.INTERNAL_ERROR)
          .extensions(Map.of("code", "DELIVERY_UNAVAILABLE"))
          .build();
    }
    if (ex instanceof org.springframework.security.access.AccessDeniedException) {
      return GraphqlErrorBuilder.newError(env)
          .message("Access denied")
          .errorType(ErrorType.FORBIDDEN)
          .extensions(Map.of("code", "ACCESS_DENIED"))
          .build();
    }
    if (ex instanceof org.springframework.validation.BindException
        || ex instanceof jakarta.validation.ConstraintViolationException
        || ex instanceof IllegalArgumentException) {
      return GraphqlErrorBuilder.newError(env)
          .message("Invalid request fields")
          .errorType(ErrorType.BAD_REQUEST)
          .extensions(Map.of("code", "VALIDATION_ERROR"))
          .build();
    }
    if (ex instanceof org.springframework.dao.DataAccessException) {
      return GraphqlErrorBuilder.newError(env)
          .message("Resource unavailable or version changed")
          .errorType(ErrorType.BAD_REQUEST)
          .extensions(Map.of("code", "VALIDATION_ERROR"))
          .build();
    }
    return null;
  }
}
