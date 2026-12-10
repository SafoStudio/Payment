package com.safostudio.payment.shared.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class BoundedRequestBodyFilterTest {
  @Test
  void preservesTheExactLimitAndRejectsOverflowWithOrWithoutContentLength() throws Exception {
    var filter = new BoundedRequestBodyFilter(request -> 8, response -> response.setStatus(413));
    for (long contentLength : new long[] {-1, 8, 9}) {
      String body = contentLength == 8 ? "12345678" : "123456789";
      var request =
          new MockHttpServletRequest("POST", "/graphql") {
            @Override
            public long getContentLengthLong() {
              return contentLength;
            }
          };
      request.setContent(body.getBytes(StandardCharsets.UTF_8));
      var response = new MockHttpServletResponse();
      var delivered = new AtomicBoolean();
      filter.doFilter(
          request,
          response,
          (wrapped, result) -> {
            delivered.set(true);
            assertEquals(
                body, new String(wrapped.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
          });
      if (contentLength == 8) {
        assertTrue(delivered.get());
        assertEquals(200, response.getStatus());
      } else {
        assertFalse(delivered.get());
        assertEquals(413, response.getStatus());
      }
    }
  }
}
