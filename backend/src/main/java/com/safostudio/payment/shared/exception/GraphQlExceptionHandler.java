package com.safostudio.payment.shared.exception;

import graphql.GraphQLError;
import graphql.GraphqlErrorBuilder;
import graphql.schema.DataFetchingEnvironment;
import java.util.Map;
import org.jspecify.annotations.NonNull;
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter;
import org.springframework.graphql.execution.ErrorType;
import org.springframework.stereotype.Component;

@Component
public class GraphQlExceptionHandler extends DataFetcherExceptionResolverAdapter {

  @Override
  protected GraphQLError resolveToSingleError(
      @NonNull Throwable ex, @NonNull DataFetchingEnvironment env) {
    return switch (ex) {
      case BusinessException be ->
          GraphqlErrorBuilder.newError(env)
              .message(be.getMessage())
              .errorType(ErrorType.BAD_REQUEST)
              .extensions(Map.of("code", be.getCode().name()))
              .build();
      case org.springframework.web.server.ResponseStatusException status
          when status.getStatusCode().value() == 503 ->
          GraphqlErrorBuilder.newError(env)
              .message("Email delivery unavailable; retry the invitation later")
              .errorType(ErrorType.INTERNAL_ERROR)
              .extensions(Map.of("code", "DELIVERY_UNAVAILABLE"))
              .build();
      case org.springframework.security.access.AccessDeniedException denied -> accessDenied(env);
      case org.springframework.dao.DataAccessException denied
          when denied.getMostSpecificCause() instanceof java.sql.SQLException sql
              && "42501".equals(sql.getSQLState()) ->
          accessDenied(env);
      case org.springframework.validation.BindException validation -> validationError(env);
      case jakarta.validation.ConstraintViolationException validation -> validationError(env);
      case IllegalArgumentException validation -> validationError(env);
      case org.springframework.dao.DataAccessException dataAccess ->
          GraphqlErrorBuilder.newError(env)
              .message("Resource unavailable or version changed")
              .errorType(ErrorType.BAD_REQUEST)
              .extensions(Map.of("code", "VALIDATION_ERROR"))
              .build();
      default -> null;
    };
  }

  private GraphQLError accessDenied(DataFetchingEnvironment env) {
    return GraphqlErrorBuilder.newError(env)
        .message("Access denied")
        .errorType(ErrorType.FORBIDDEN)
        .extensions(Map.of("code", "ACCESS_DENIED"))
        .build();
  }

  private GraphQLError validationError(DataFetchingEnvironment env) {
    return GraphqlErrorBuilder.newError(env)
        .message("Invalid request fields")
        .errorType(ErrorType.BAD_REQUEST)
        .extensions(Map.of("code", "VALIDATION_ERROR"))
        .build();
  }
}
