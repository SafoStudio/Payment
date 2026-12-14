package com.safostudio.payment.operations;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "spring.config.location=classpath:application-access-test.yaml")
@ActiveProfiles("access-test")
class OperationsSecurityIT {
  @Autowired FilterChainProxy security;

  @Test
  void probeAndManagementRulesUseTheMethodPortAndPeer() throws Exception {
    assertEquals(200, status("GET", "/readyz", 8080, "192.0.2.1"));
    assertEquals(200, status("HEAD", "/livez", 8080, "192.0.2.1"));
    assertEquals(200, status("GET", "/actuator/prometheus", 8081, "127.0.0.1"));
    assertEquals(403, status("GET", "/actuator/prometheus", 8080, "127.0.0.1"));
    assertEquals(403, status("GET", "/actuator/prometheus", 8081, "192.0.2.1"));
    assertEquals(403, status("GET", "/actuator/env", 8081, "127.0.0.1"));
    assertEquals(403, status("OPTIONS", "/livez", 8080, "127.0.0.1"));
  }

  private int status(String method, String path, int port, String peer) throws Exception {
    var request = new MockHttpServletRequest(method, path);
    request.setServletPath(path);
    request.setLocalPort(port);
    request.setRemoteAddr(peer);
    var response = new MockHttpServletResponse();
    security.doFilter(request, response, new MockFilterChain());
    return response.getStatus();
  }
}
