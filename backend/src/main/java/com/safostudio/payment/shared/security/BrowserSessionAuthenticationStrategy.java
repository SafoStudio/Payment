package com.safostudio.payment.shared.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy;
import org.springframework.security.web.authentication.session.SessionAuthenticationException;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class BrowserSessionAuthenticationStrategy implements SessionAuthenticationStrategy {
  static final String SESSION_IDENTITY = BrowserSessionAuthenticationStrategy.class.getName();

  private final UserDetailsService users;
  private final CsrfTokenRepository csrfTokens;
  private final ChangeSessionIdAuthenticationStrategy rotate =
      new ChangeSessionIdAuthenticationStrategy();

  @Override
  public void onAuthentication(
      Authentication authentication, HttpServletRequest request, HttpServletResponse response) {
    AppUserDetails identity;
    try {
      identity =
          authentication.getPrincipal() instanceof AppUserDetails principal
              ? principal
              : (AppUserDetails) users.loadUserByUsername(authentication.getName());
    } catch (UsernameNotFoundException unknown) {
      throw new SessionAuthenticationException("Identity unavailable");
    }
    if (!identity.isEnabled()) throw new SessionAuthenticationException("Identity unavailable");
    rotate.onAuthentication(authentication, request, response);
    csrfTokens.saveToken(null, request, response);
    request
        .getSession(true)
        .setAttribute(SESSION_IDENTITY, identity.forSession(identity.getAuthenticatedAt()));
  }
}
