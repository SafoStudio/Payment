package com.safostudio.payment.merchant.service;

import com.safostudio.payment.merchant.domain.ApiKeyToken;
import com.safostudio.payment.merchant.repository.ApiKeyRepository;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class ApiKeyAuthentication {
  private final ApiKeyRepository repository;
  private final PlatformTransactionManager transactionManager;

  public ExecutionContext authenticate(String credential, String requestId) {
    if (ExecutionContexts.current() != null
        || TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("API key authentication requires an empty request context");
    ApiKeyToken token;
    try {
      token = ApiKeyToken.parse(credential);
    } catch (IllegalArgumentException invalid) {
      throw new BadCredentialsException("Invalid merchant credential");
    }
    try {
      var identity =
          new TransactionTemplate(transactionManager)
              .execute(
                  status ->
                      repository
                          .authenticate(token, requestId)
                          .orElseThrow(
                              () -> new BadCredentialsException("Invalid merchant credential")));
      return new ExecutionContext(
          ExecutionContext.Scope.ORGANIZATION,
          ExecutionContext.Actor.API_KEY,
          identity.id(),
          null,
          0,
          identity.organizationId(),
          null,
          ExecutionContext.Environment.valueOf(identity.environment()),
          Set.copyOf(identity.scopes()),
          identity.version(),
          requestId,
          null,
          null,
          null,
          null,
          null);
    } catch (DataAccessException failure) {
      for (Throwable cause = failure; cause != null; cause = cause.getCause())
        if (cause instanceof java.sql.SQLException sql && "P0001".equals(sql.getSQLState()))
          throw new RateLimited();
      throw failure;
    }
  }

  public static final class RateLimited extends RuntimeException {
    public RateLimited() {
      super("Merchant API rate limit exceeded");
    }
  }
}
