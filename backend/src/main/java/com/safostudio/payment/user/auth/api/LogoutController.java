package com.safostudio.payment.user.auth.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.logout.CookieClearingLogoutHandler;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/auth")
public class LogoutController {

  private final SecurityContextLogoutHandler logoutHandler = new SecurityContextLogoutHandler();
  private final CookieClearingLogoutHandler cookie = new CookieClearingLogoutHandler("JSESSIONID");

  @PostMapping("/logout")
  public ResponseEntity<Map<String, Object>> logout(
      Authentication authentication,
      HttpServletRequest httpRequest,
      HttpServletResponse httpResponse) {
    logoutHandler.logout(httpRequest, httpResponse, authentication);
    cookie.logout(httpRequest, httpResponse, authentication);

    return ResponseEntity.ok(Map.of("loggedOut", true));
  }
}
