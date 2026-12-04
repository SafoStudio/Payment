package com.safostudio.payment.merchant.api;

import com.safostudio.payment.merchant.service.ApiKeyAuthentication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;

@Configuration
public class MerchantApiSecurity {
  @Bean
  @Order(2)
  SecurityFilterChain merchantApiChain(HttpSecurity http, ApiKeyAuthentication keys)
      throws Exception {
    return http.securityMatcher("/api/v1/**")
        .httpBasic(c -> c.disable())
        .formLogin(c -> c.disable())
        .logout(c -> c.disable())
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .securityContext(s -> s.securityContextRepository(new NullSecurityContextRepository()))
        .requestCache(c -> c.disable())
        .csrf(c -> c.ignoringRequestMatchers("/api/v1/**"))
        .authorizeHttpRequests(a -> a.anyRequest().authenticated())
        .exceptionHandling(
            e ->
                e.authenticationEntryPoint(
                        (r, s, x) -> ApiKeyFilter.error(s, 401, "UNAUTHENTICATED"))
                    .accessDeniedHandler((r, s, x) -> ApiKeyFilter.error(s, 403, "FORBIDDEN")))
        .addFilterBefore(new ApiKeyFilter(keys), AuthorizationFilter.class)
        .build();
  }
}
