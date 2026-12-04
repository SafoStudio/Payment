package com.safostudio.payment.provider.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableConfigurationProperties(MockWebhookSettings.class)
public class MockWebhookConfiguration {
  @Bean
  @Order(1)
  @ConditionalOnProperty(name = "payment.mock-webhooks.enabled", havingValue = "true")
  SecurityFilterChain mockWebhookSecurity(HttpSecurity http) throws Exception {
    return http.securityMatcher("/webhooks/mock/**")
        .sessionManagement(
            session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
        .csrf(csrf -> csrf.ignoringRequestMatchers("/webhooks/mock/**"))
        .build();
  }
}
