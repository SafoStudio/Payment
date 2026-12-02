package com.safostudio.payment.shared.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.filter.OncePerRequestFilter;

/** Reload global authorization every request; organization roles never enter the session. */
public class AppUserDetailsNormalizingFilter extends OncePerRequestFilter {
  private final UserDetailsService users;
  private final SecurityContextRepository contexts;

  public AppUserDetailsNormalizingFilter(
      UserDetailsService users, SecurityContextRepository contexts) {
    this.users = users;
    this.contexts = contexts;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    var auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken)) {
      try {
        var fresh = (AppUserDetails) users.loadUserByUsername(auth.getName());
        var previous = auth.getPrincipal() instanceof AppUserDetails p ? p : null;
        if (!fresh.isEnabled()
            || (previous != null && previous.getAuthVersion() != fresh.getAuthVersion())) {
          invalidate(request);
        } else {
          if (previous != null) fresh = fresh.keepAuthenticationTime(previous.getAuthenticatedAt());
          var context = SecurityContextHolder.createEmptyContext();
          context.setAuthentication(
              UsernamePasswordAuthenticationToken.authenticated(
                  fresh, null, fresh.getAuthorities()));
          SecurityContextHolder.setContext(context);
          contexts.saveContext(context, request, response);
        }
      } catch (UsernameNotFoundException ignored) {
        invalidate(request);
      }
    }
    chain.doFilter(request, response);
  }

  private void invalidate(HttpServletRequest request) {
    SecurityContextHolder.clearContext();
    var session = request.getSession(false);
    if (session != null) session.invalidate();
  }
}
