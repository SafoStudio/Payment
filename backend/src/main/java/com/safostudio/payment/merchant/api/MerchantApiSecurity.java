package com.safostudio.payment.merchant.api;

import com.safostudio.payment.merchant.service.ApiKeyAuthentication;
import com.safostudio.payment.shared.security.BoundedRequestBodyFilter;
import com.safostudio.payment.user.auth.api.IdentityRequestLimiter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.RequestCacheConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;

@Configuration
public class MerchantApiSecurity {
  @Bean
  @Order(2)
  SecurityFilterChain merchantApiChain(
      HttpSecurity http, ApiKeyAuthentication keys, IdentityRequestLimiter requests) {
    return http.securityMatcher("/api/v1/**")
        .httpBasic(AbstractHttpConfigurer::disable)
        .formLogin(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable)
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .securityContext(s -> s.securityContextRepository(new NullSecurityContextRepository()))
        .requestCache(RequestCacheConfigurer::disable)
        .csrf(c -> c.ignoringRequestMatchers("/api/v1/**"))
        .authorizeHttpRequests(a -> a.anyRequest().authenticated())
        .exceptionHandling(
            e ->
                e.authenticationEntryPoint(
                        (r, s, x) -> ApiKeyFilter.error(s, 401, ApiKeyFilter.UNAUTHENTICATED))
                    .accessDeniedHandler((r, s, x) -> ApiKeyFilter.error(s, 403, "FORBIDDEN")))
        .addFilterBefore(new ApiKeyFilter(keys, requests), AuthorizationFilter.class)
        .addFilterAfter(
            new BoundedRequestBodyFilter(
                request -> "POST".equals(request.getMethod()) ? 16 * 1024 : 0,
                response -> ApiKeyFilter.error(response, 413, "PAYLOAD_TOO_LARGE")),
            ApiKeyFilter.class)
        .build();
  }
}
