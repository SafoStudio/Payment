package com.safostudio.payment.user.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.user.auth.api.LogoutController;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;

class LogoutControllerTest {
  @Test
  void clearsOnlyTheConfiguredSessionCookieOnLogout() {
    var controller = new LogoutController("PAYMENT_APP_SESSION");
    var request = new MockHttpServletRequest();
    var response = new MockHttpServletResponse();
    var session = new MockHttpSession();
    request.setSession(session);

    controller.logout(null, request, response);

    assertTrue(session.isInvalid());
    var cleared = response.getCookie("PAYMENT_APP_SESSION");
    assertNotNull(cleared);
    assertEquals(0, cleared.getMaxAge());
    assertNull(response.getCookie("JSESSIONID"));
  }
}
