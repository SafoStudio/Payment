package com.safostudio.payment.operations;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.util.matcher.IpAddressMatcher;

@Configuration
public class OperationsSecurity {
  @Bean
  @Order(0)
  SecurityFilterChain probes(HttpSecurity http, @Value("${management.server.port:8081}") int port) {
    var localIpv4 = new IpAddressMatcher("127.0.0.0/8");
    var localIpv6 = new IpAddressMatcher("::1");
    String[] probes = {"/livez", "/readyz"};
    String[] management = {
      "/actuator/health",
      "/actuator/health/liveness",
      "/actuator/health/readiness",
      "/actuator/prometheus"
    };
    AuthorizationManager<RequestAuthorizationContext> loopback =
        (authentication, context) -> {
          var request = context.getRequest();
          return new AuthorizationDecision(
              request.getLocalPort() == port
                  && (localIpv4.matches(request) || localIpv6.matches(request)));
        };
    return http.securityMatcher("/actuator", "/actuator/**", "/livez", "/readyz")
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .securityContext(s -> s.securityContextRepository(new NullSecurityContextRepository()))
        .requestCache(cache -> cache.disable())
        .authorizeHttpRequests(
            auth ->
                auth.requestMatchers(HttpMethod.GET, probes)
                    .permitAll()
                    .requestMatchers(HttpMethod.HEAD, probes)
                    .permitAll()
                    .requestMatchers(HttpMethod.GET, management)
                    .access(loopback)
                    .requestMatchers(HttpMethod.HEAD, management)
                    .access(loopback)
                    .anyRequest()
                    .denyAll())
        .build();
  }
}
