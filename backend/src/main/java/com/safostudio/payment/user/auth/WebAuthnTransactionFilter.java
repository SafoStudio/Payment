package com.safostudio.payment.user.auth;

import com.safostudio.payment.organization.service.OrganizationAuthorization;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.user.repository.UserRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.NonNull;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Wraps library-owned WebAuthn ceremonies in a single transaction.
 *
 * <p>Spring Security WebAuthn repositories (JdbcPublicKeyCredentialUserEntityRepository,
 * JdbcUserCredentialRepository) are not @Transactional. With Hikari auto-commit=false, each
 * statement would be rolled back on connection close, breaking the user_entities ->
 * user_credentials insert sequence (FK violation).
 */
public class WebAuthnTransactionFilter extends OncePerRequestFilter {
  private static final PathPatternRequestMatcher.Builder PATHS =
      PathPatternRequestMatcher.withDefaults();
  private static final RequestMatcher CEREMONIES =
      new OrRequestMatcher(
          WebAuthnCredentialChangeFilter.ENROLLMENT,
          PATHS.matcher(HttpMethod.POST, "/webauthn/authenticate/options"),
          PATHS.matcher(HttpMethod.POST, "/login/webauthn"));

  private final TransactionTemplate transactionTemplate;
  private final OrganizationAuthorization authorization;
  private final ExecutionTransactions scopedTransactions;
  private final UserRepository users;

  public WebAuthnTransactionFilter(
      TransactionTemplate transactionTemplate,
      OrganizationAuthorization authorization,
      ExecutionTransactions scopedTransactions,
      UserRepository users) {
    this.transactionTemplate = transactionTemplate;
    this.authorization = authorization;
    this.scopedTransactions = scopedTransactions;
    this.users = users;
  }

  @Override
  protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
    return !CEREMONIES.matches(request);
  }

  @Override
  protected void doFilterInternal(
      @NonNull HttpServletRequest request,
      @NonNull HttpServletResponse response,
      @NonNull FilterChain filterChain) {
    if (WebAuthnCredentialChangeFilter.ENROLLMENT.matches(request)) {
      enroll(request, response, filterChain);
    } else {
      transactionTemplate.executeWithoutResult(status -> proceed(request, response, filterChain));
    }
  }

  private void enroll(HttpServletRequest request, HttpServletResponse response, FilterChain chain) {
    ExecutionContext context;
    try {
      context =
          authorization.resolve(
              null, ExecutionContext.Environment.SANDBOX, false, UUID.randomUUID().toString());
    } catch (AccessDeniedException expired) {
      response.setStatus(HttpStatus.UNAUTHORIZED.value());
      return;
    }
    scopedTransactions.write(
        context,
        () -> {
          var user = users.findByIdForUpdate(context.actorId()).orElse(null);
          if (user == null
              || !user.isActive()
              || user.getAuthVersion() != context.authenticationVersion()) {
            response.setStatus(HttpStatus.UNAUTHORIZED.value());
          } else if (!RecentAuthentication.isRecent(context.authenticatedAt(), Instant.now())) {
            RecentAuthentication.reject(response);
          } else {
            proceed(request, response, chain);
          }
          return null;
        });
  }

  private static void proceed(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain) {
    try {
      chain.doFilter(request, response);
    } catch (ServletException | IOException e) {
      throw new TransactionSystemException("WebAuthn request failed inside transaction", e);
    }
  }
}
