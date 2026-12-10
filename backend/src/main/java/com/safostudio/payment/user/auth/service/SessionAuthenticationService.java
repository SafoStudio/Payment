package com.safostudio.payment.user.auth.service;

import com.safostudio.payment.shared.security.BrowserSessionAuthenticationStrategy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.CredentialsContainer;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class SessionAuthenticationService {
  private final SecurityContextRepository contexts;
  private final BrowserSessionAuthenticationStrategy sessions;

  public void establish(
      Authentication authentication, HttpServletRequest request, HttpServletResponse response) {
    sessions.onAuthentication(authentication, request, response);
    if (authentication instanceof CredentialsContainer credentials) credentials.eraseCredentials();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(authentication);
    SecurityContextHolder.setContext(context);
    contexts.saveContext(context, request, response);
  }
}
