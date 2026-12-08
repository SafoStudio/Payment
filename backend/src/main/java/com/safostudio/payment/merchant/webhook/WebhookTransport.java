package com.safostudio.payment.merchant.webhook;

import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.springframework.stereotype.Component;

/**
 * Bounded HTTP/1.1 sender: pinned DNS, TLS hostname checks, no proxy, redirects or response bodies.
 */
@Component
public final class WebhookTransport {
  private static final String INVALID_HTTP_RESPONSE = "INVALID_HTTP_RESPONSE";
  private static final java.util.concurrent.ScheduledExecutorService DEADLINES =
      java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("webhook-io-deadline").factory());
  private final WebhookDestinationPolicy policy;

  public record Delivery(
      String destination,
      Environment environment,
      UUID event,
      UUID delivery,
      UUID endpoint,
      int keyVersion,
      String secret,
      String body) {}

  public WebhookTransport(WebhookDestinationPolicy policy) {
    this.policy = policy;
  }

  public record Result(Integer status, String error, int retrySeconds) {}

  private record ResponseHeaders(int status, int retrySeconds, int budget) {}

  public Result send(Delivery delivery) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    try {
      var target = policy.resolve(delivery.destination(), delivery.environment());
      byte[] bytes = delivery.body().getBytes(StandardCharsets.UTF_8);
      if (bytes.length > 65536) return new Result(null, INVALID_HTTP_RESPONSE, 0);
      return sendToTarget(target, delivery, bytes, deadline);
    } catch (WebhookDestinationPolicy.DnsUnavailable unavailable) {
      return new Result(null, "DNS_UNAVAILABLE", 0);
    } catch (IOException failure) {
      return new Result(null, "NETWORK_ERROR", 0);
    } catch (IllegalArgumentException failure) {
      return new Result(null, "DESTINATION_BLOCKED", 0);
    }
  }

  private Result sendToTarget(
      WebhookDestinationPolicy.Target target, Delivery delivery, byte[] bytes, long deadline)
      throws IOException {
    try (var tcp = new Socket()) {
      connect(tcp, target, deadline);
      var guard =
          DEADLINES.schedule(
              () -> closeQuietly(tcp),
              Math.clamp(deadline - System.nanoTime(), 1L, Long.MAX_VALUE),
              TimeUnit.NANOSECONDS);
      try (var connection = secureConnection(tcp, target, deadline)) {
        writeRequest(connection, target, delivery, bytes);
        return readResponse(connection, deadline);
      } finally {
        guard.cancel(false);
      }
    }
  }

  private static void connect(Socket socket, WebhookDestinationPolicy.Target target, long deadline)
      throws IOException {
    var address =
        target
            .addresses()
            .get(
                java.util.concurrent.ThreadLocalRandom.current()
                    .nextInt(target.addresses().size()));
    socket.connect(new InetSocketAddress(address, target.port()), remaining(deadline, 3000));
    socket.setSoTimeout(remaining(deadline, 5000));
  }

  private static void closeQuietly(Socket socket) {
    try {
      socket.close();
    } catch (IOException ignored) {
      // Closing from the deadline thread only interrupts blocked socket I/O.
    }
  }

  private static Socket secureConnection(
      Socket tcp, WebhookDestinationPolicy.Target target, long deadline) throws IOException {
    if (!target.tls()) return tcp;
    var tls =
        (SSLSocket)
            ((SSLSocketFactory) SSLSocketFactory.getDefault())
                .createSocket(tcp, target.uri().getHost(), target.port(), true);
    try {
      var parameters = tls.getSSLParameters();
      parameters.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
      parameters.setEndpointIdentificationAlgorithm("HTTPS");
      if (!target.uri().getHost().contains(":"))
        parameters.setServerNames(java.util.List.of(new SNIHostName(target.uri().getHost())));
      tls.setSSLParameters(parameters);
      tls.setSoTimeout(remaining(deadline, 5000));
      tls.startHandshake();
      return tls;
    } catch (IOException | RuntimeException failure) {
      closeQuietly(tls);
      throw failure;
    }
  }

  private static void writeRequest(
      Socket connection, WebhookDestinationPolicy.Target target, Delivery delivery, byte[] bytes)
      throws IOException {
    long timestamp = Instant.now().getEpochSecond();
    String path = target.uri().getRawPath();
    if (path == null || path.isEmpty()) path = "/";
    String headers = requestHeaders(target, delivery, bytes, timestamp, path);
    var output = connection.getOutputStream();
    output.write(headers.getBytes(StandardCharsets.US_ASCII));
    output.write(bytes);
    output.flush();
  }

  private static String requestHeaders(
      WebhookDestinationPolicy.Target target,
      Delivery delivery,
      byte[] bytes,
      long timestamp,
      String path) {
    return "POST "
        + path
        + " HTTP/1.1\r\nHost: "
        + target.uri().getRawAuthority()
        + "\r\nContent-Type: application/json\r\nContent-Length: "
        + bytes.length
        + "\r\nConnection: close\r\nUser-Agent: PaymentHub-Webhooks/1\r\nWebhook-Id: "
        + delivery.event()
        + "\r\nWebhook-Delivery-Id: "
        + delivery.delivery()
        + "\r\nWebhook-Endpoint-Id: "
        + delivery.endpoint()
        + "\r\nWebhook-Timestamp: "
        + timestamp
        + "\r\nWebhook-Key-Id: "
        + delivery.keyVersion()
        + "\r\nWebhook-Signature: "
        + WebhookSignatures.sign(delivery.secret(), timestamp, bytes)
        + "\r\n\r\n";
  }

  private static Result readResponse(Socket connection, long deadline) throws IOException {
    var input = new BufferedInputStream(connection.getInputStream());
    int budget = 16384;
    for (int interim = 0; interim < 4; interim++) {
      String statusLine = line(input, connection, deadline);
      budget -= statusLine.length() + 2;
      if (!statusLine.matches("HTTP/1\\.[01] [1-5](?-U)\\d{2}( [\\x20-\\x7e]*)?"))
        return invalidResponse();
      ResponseHeaders headers = readHeaders(input, connection, deadline, budget, statusLine);
      if (headers == null) return invalidResponse();
      budget = headers.budget();
      if (headers.status() >= 300 && headers.status() < 400)
        return new Result(headers.status(), "REDIRECT_BLOCKED", 0);
      if (headers.status() >= 200)
        return new Result(headers.status(), null, headers.retrySeconds());
    }
    return invalidResponse();
  }

  private static ResponseHeaders readHeaders(
      BufferedInputStream input, Socket socket, long deadline, int budget, String statusLine)
      throws IOException {
    int status = Integer.parseInt(statusLine.substring(9, 12));
    int retry = 0;
    while (true) {
      String header = line(input, socket, deadline);
      budget -= header.length() + 2;
      if (budget < 0) return null;
      if (header.isEmpty()) return new ResponseHeaders(status, retry, budget);
      int colon = header.indexOf(':');
      if (colon < 1) return null;
      if (isRetryAfter(header, colon)) retry = retryAfterSeconds(header, colon);
    }
  }

  private static boolean isRetryAfter(String header, int colon) {
    return header.substring(0, colon).toLowerCase(Locale.ROOT).equals("retry-after");
  }

  private static int retryAfterSeconds(String header, int colon) {
    String value = header.substring(colon + 1).strip();
    return value.matches("(?-U)\\d{1,6}") ? Math.clamp(Integer.parseInt(value), 0, 3600) : 0;
  }

  private static Result invalidResponse() {
    return new Result(null, INVALID_HTTP_RESPONSE, 0);
  }

  private static int remaining(long deadline, int maximum) throws java.net.SocketTimeoutException {
    long milliseconds = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
    if (milliseconds <= 0) throw new java.net.SocketTimeoutException("Webhook deadline elapsed");
    return (int) Math.clamp(milliseconds, 1L, maximum);
  }

  private static String line(BufferedInputStream input, Socket socket, long deadline)
      throws IOException {
    var buffer = new ByteArrayOutputStream();
    int previous = -1;
    for (int n = 0; n < 4096; n++) {
      socket.setSoTimeout(remaining(deadline, 5000));
      int current = input.read();
      if (current < 0) throw new IOException("Incomplete webhook response");
      if (previous == '\r' && current == '\n') {
        var bytes = buffer.toByteArray();
        return new String(bytes, 0, bytes.length - 1, StandardCharsets.US_ASCII);
      }
      if (current != '\r' && (current < 32 || current > 126))
        throw new IOException("Invalid webhook response header");
      buffer.write(current);
      previous = current;
    }
    throw new IOException("Webhook response header too large");
  }
}
