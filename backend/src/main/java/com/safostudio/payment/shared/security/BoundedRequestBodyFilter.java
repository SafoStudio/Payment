package com.safostudio.payment.shared.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.function.ToIntFunction;
import org.springframework.web.filter.OncePerRequestFilter;

/** Bounds accepted request bodies before JSON decoding, including chunked requests. */
public final class BoundedRequestBodyFilter extends OncePerRequestFilter {
  @FunctionalInterface
  public interface Rejection {
    void write(HttpServletResponse response) throws IOException;
  }

  private final ToIntFunction<HttpServletRequest> limit;
  private final Rejection rejection;

  public BoundedRequestBodyFilter(ToIntFunction<HttpServletRequest> limit, Rejection rejection) {
    this.limit = limit;
    this.rejection = rejection;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    int maximum = limit.applyAsInt(request);
    if (maximum <= 0) {
      chain.doFilter(request, response);
      return;
    }
    if (request.getContentLengthLong() > maximum) {
      rejection.write(response);
      return;
    }
    byte[] body = request.getInputStream().readNBytes(maximum + 1);
    if (body.length > maximum) {
      rejection.write(response);
      return;
    }
    chain.doFilter(new BufferedRequest(request, body), response);
  }

  private static final class BufferedRequest extends HttpServletRequestWrapper {
    private final int length;
    private final ServletInputStream stream;

    BufferedRequest(HttpServletRequest request, byte[] body) {
      super(request);
      length = body.length;
      var input = new ByteArrayInputStream(body);
      stream =
          new ServletInputStream() {
            @Override
            public int read() {
              return input.read();
            }

            @Override
            public int read(byte[] bytes, int offset, int size) {
              return input.read(bytes, offset, size);
            }

            @Override
            public boolean isFinished() {
              return input.available() == 0;
            }

            @Override
            public boolean isReady() {
              return true;
            }

            @Override
            public void setReadListener(ReadListener listener) {
              throw new UnsupportedOperationException("Request decoding is synchronous");
            }
          };
    }

    @Override
    public ServletInputStream getInputStream() {
      return stream;
    }

    @Override
    public BufferedReader getReader() {
      var encoding = getCharacterEncoding();
      var charset = encoding == null ? StandardCharsets.ISO_8859_1 : Charset.forName(encoding);
      return new BufferedReader(new InputStreamReader(stream, charset));
    }

    @Override
    public int getContentLength() {
      return length;
    }

    @Override
    public long getContentLengthLong() {
      return length;
    }
  }
}
