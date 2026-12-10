package com.safostudio.payment.user.auth;

import com.safostudio.payment.organization.service.OrganizationAuthorization;
import com.safostudio.payment.shared.security.AppUserDetailsNormalizingFilter;
import com.safostudio.payment.shared.security.BoundedRequestBodyFilter;
import com.safostudio.payment.shared.security.BrowserSessionAuthenticationStrategy;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.user.auth.api.IdentityRequestLimiter;
import com.safostudio.payment.user.repository.UserRepository;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.logout.LogoutFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.webauthn.authentication.WebAuthnAuthenticationFilter;
import org.springframework.security.web.webauthn.management.JdbcPublicKeyCredentialUserEntityRepository;
import org.springframework.security.web.webauthn.management.JdbcUserCredentialRepository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

  @Bean
  AuthenticationManager authenticationManager(
      DatabaseUserDetailsService uds, PasswordEncoder passwordEncoder) {
    DaoAuthenticationProvider provider = new DaoAuthenticationProvider(uds);
    provider.setPasswordEncoder(passwordEncoder);
    return new ProviderManager(provider);
  }

  @Bean
  SecurityFilterChain filterChain(
      HttpSecurity http,
      DatabaseUserDetailsService uds,
      BrowserSessionAuthenticationStrategy sessions,
      SecurityContextRepository securityContextRepository,
      CsrfTokenRepository csrfTokens,
      PlatformTransactionManager transactionManager,
      OrganizationAuthorization authorization,
      ExecutionTransactions transactions,
      UserRepository users,
      IdentityRequestLimiter limits,
      Clock clock,
      Environment environment,
      @Value("${payment.security.session-max-age:PT12H}") Duration sessionMaxAge,
      @Value("${payment.security.rp-id:localhost}") String relyingParty,
      @Value("${payment.security.browser-origins:http://localhost:4200,http://localhost:8080}")
          String[] browserOrigins) {
    boolean prod = environment.acceptsProfiles(Profiles.of("prod"));
    validateBrowserOrigins(relyingParty, browserOrigins, prod);
    AppUserDetailsNormalizingFilter normalizerFilter =
        new AppUserDetailsNormalizingFilter(uds, clock, sessionMaxAge);

    WebAuthnTransactionFilter webauthnTxFilter =
        new WebAuthnTransactionFilter(
            new TransactionTemplate(transactionManager), authorization, transactions, users);
    var denied = new AccessDeniedHandlerImpl();

    return http.securityContext(sc -> sc.securityContextRepository(securityContextRepository))
        .exceptionHandling(
            exceptions ->
                exceptions
                    .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED))
                    .accessDeniedHandler(
                        (request, response, failure) -> {
                          if (failure instanceof CsrfException) {
                            response.setHeader("X-CSRF-Rejected", "1");
                            response.setHeader("Cache-Control", "no-store");
                            response.setStatus(HttpStatus.FORBIDDEN.value());
                          } else {
                            denied.handle(request, response, failure);
                          }
                        }))
        .authorizeHttpRequests(
            auth ->
                auth.requestMatchers("/auth/**")
                    .permitAll()
                    .requestMatchers("/graphql", "/graphiql/**")
                    .permitAll()
                    .requestMatchers("/webauthn/authenticate/**", "/login/webauthn")
                    .permitAll()
                    .requestMatchers(HttpMethod.DELETE, "/webauthn/register/**")
                    .denyAll()
                    .requestMatchers("/webauthn/register/**", "/webauthn/credentials/**")
                    .authenticated()
                    .anyRequest()
                    .authenticated())
        .logout(logout -> logout.disable())
        .webAuthn(
            webAuthn ->
                webAuthn
                    .rpId(relyingParty)
                    .rpName("Payment Platform")
                    .allowedOrigins(browserOrigins)
                    .disableDefaultRegistrationPage(true)
                    .creationOptionsRepository(new PasskeyCreationOptions(clock))
                    .withObjectPostProcessor(
                        new ObjectPostProcessor<WebAuthnAuthenticationFilter>() {
                          @Override
                          public <T extends WebAuthnAuthenticationFilter> T postProcess(T filter) {
                            filter.setSessionAuthenticationStrategy(sessions);
                            filter.setSecurityContextRepository(securityContextRepository);
                            return filter;
                          }
                        }))
        .csrf(
            csrf ->
                csrf.csrfTokenRepository(csrfTokens)
                    .csrfTokenRequestHandler(new BrowserCsrfTokenHandler()))
        .addFilterBefore(normalizerFilter, LogoutFilter.class)
        .addFilterAfter(
            new BrowserRequestLimitsFilter(limits), AppUserDetailsNormalizingFilter.class)
        .addFilterAfter(
            new BoundedRequestBodyFilter(
                BrowserRequestLimitsFilter::maxBody,
                response -> BrowserRequestLimitsFilter.reject(response, 413, "PAYLOAD_TOO_LARGE")),
            BrowserRequestLimitsFilter.class)
        .addFilterAfter(new WebAuthnCredentialChangeFilter(), LogoutFilter.class)
        .addFilterBefore(webauthnTxFilter, UsernamePasswordAuthenticationFilter.class)
        .build();
  }

  private static void validateBrowserOrigins(String rpId, String[] origins, boolean prod) {
    if (origins.length == 0) throw new IllegalStateException("Browser origins must be configured");
    for (String entry : origins) {
      var origin = URI.create(entry);
      var host = origin.getHost();
      boolean https = "https".equals(origin.getScheme());
      if (host == null
          || !(host.equals(rpId) || host.endsWith("." + rpId))
          || origin.getRawUserInfo() != null
          || origin.getRawQuery() != null
          || origin.getRawFragment() != null
          || !origin.getRawPath().isEmpty()
          || (!https && (prod || !"http".equals(origin.getScheme()) || !"localhost".equals(host))))
        throw new IllegalStateException("Invalid configured browser origin for the WebAuthn RP");
    }
  }

  @Bean
  PasswordEncoder passwordEncoder() {
    return new BCryptPasswordEncoder();
  }

  @Bean
  JdbcPublicKeyCredentialUserEntityRepository userEntities(JdbcOperations jdbc) {
    return new JdbcPublicKeyCredentialUserEntityRepository(jdbc);
  }

  @Bean
  JdbcUserCredentialRepository userCredentials(JdbcOperations jdbc) {
    return new JdbcUserCredentialRepository(jdbc);
  }

  @Bean
  SecurityContextRepository securityContextRepository() {
    return new HttpSessionSecurityContextRepository();
  }

  @Bean
  CsrfTokenRepository browserCsrfTokens() {
    return new HttpSessionCsrfTokenRepository();
  }
}
