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
  private static final java.util.concurrent.ScheduledExecutorService DEADLINES =
      java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("webhook-io-deadline").factory());
  private final WebhookDestinationPolicy policy;

  public WebhookTransport(WebhookDestinationPolicy policy) {
    this.policy = policy;
  }

  public record Result(Integer status, String error, int retrySeconds) {}

  public Result send(
      String destination,
      Environment environment,
      UUID event,
      UUID delivery,
      UUID endpoint,
      int keyVersion,
      String secret,
      String body) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    try {
      var target = policy.resolve(destination, environment);
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      if (bytes.length > 65536) return new Result(null, "INVALID_HTTP_RESPONSE", 0);
      try (var tcp = new Socket()) {
        var guard =
            DEADLINES.schedule(
                () -> {
                  try {
                    tcp.close();
                  } catch (IOException ignored) {
                  }
                },
                Math.max(1, deadline - System.nanoTime()),
                TimeUnit.NANOSECONDS);
        try {
          tcp.connect(
              new InetSocketAddress(
                  target
                      .addresses()
                      .get(
                          java.util.concurrent.ThreadLocalRandom.current()
                              .nextInt(target.addresses().size())),
                  target.port()),
              remaining(deadline, 3000));
          tcp.setSoTimeout(remaining(deadline, 5000));
          Socket socket = tcp;
          if (target.tls()) {
            var tls =
                (SSLSocket)
                    ((SSLSocketFactory) SSLSocketFactory.getDefault())
                        .createSocket(tcp, target.uri().getHost(), target.port(), true);
            var parameters = tls.getSSLParameters();
            parameters.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            if (!target.uri().getHost().contains(":"))
              parameters.setServerNames(java.util.List.of(new SNIHostName(target.uri().getHost())));
            tls.setSSLParameters(parameters);
            tls.setSoTimeout(remaining(deadline, 5000));
            tls.startHandshake();
            socket = tls;
          }
          try (var connection = socket) {
            var timestamp = Instant.now().getEpochSecond();
            var path = target.uri().getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            var host = target.uri().getRawAuthority();
            String headers =
                "POST "
                    + path
                    + " HTTP/1.1\r\nHost: "
                    + host
                    + "\r\nContent-Type: application/json\r\nContent-Length: "
                    + bytes.length
                    + "\r\nConnection: close\r\nUser-Agent: PaymentHub-Webhooks/1\r\nWebhook-Id: "
                    + event
                    + "\r\nWebhook-Delivery-Id: "
                    + delivery
                    + "\r\nWebhook-Endpoint-Id: "
                    + endpoint
                    + "\r\nWebhook-Timestamp: "
                    + timestamp
                    + "\r\nWebhook-Key-Id: "
                    + keyVersion
                    + "\r\nWebhook-Signature: "
                    + WebhookSignatures.sign(secret, timestamp, bytes)
                    + "\r\n\r\n";
            var output = connection.getOutputStream();
            output.write(headers.getBytes(StandardCharsets.US_ASCII));
            output.write(bytes);
            output.flush();
            var input = new BufferedInputStream(connection.getInputStream());
            int budget = 16384;
            for (int interim = 0; interim < 4; interim++) {
              String statusLine = line(input, connection, deadline);
              budget -= statusLine.length() + 2;
              if (!statusLine.matches("HTTP/1\\.[01] [1-5][0-9]{2}( [\\x20-\\x7e]*)?"))
                return new Result(null, "INVALID_HTTP_RESPONSE", 0);
              int status = Integer.parseInt(statusLine.substring(9, 12)), retry = 0;
              while (true) {
                String header = line(input, connection, deadline);
                budget -= header.length() + 2;
                if (budget < 0) return new Result(null, "INVALID_HTTP_RESPONSE", 0);
                if (header.isEmpty()) break;
                int colon = header.indexOf(':');
                if (colon < 1) return new Result(null, "INVALID_HTTP_RESPONSE", 0);
                if (header.substring(0, colon).toLowerCase(Locale.ROOT).equals("retry-after")) {
                  var value = header.substring(colon + 1).strip();
                  if (value.matches("[0-9]{1,6}")) retry = Math.min(3600, Integer.parseInt(value));
                }
              }
              if (status >= 300 && status < 400) return new Result(status, "REDIRECT_BLOCKED", 0);
              if (status >= 200) return new Result(status, null, retry);
            }
            return new Result(null, "INVALID_HTTP_RESPONSE", 0);
          }
        } finally {
          guard.cancel(false);
        }
      }
    } catch (WebhookDestinationPolicy.Blocked blocked) {
      return new Result(null, "DESTINATION_BLOCKED", 0);
    } catch (WebhookDestinationPolicy.DnsUnavailable unavailable) {
      return new Result(null, "DNS_UNAVAILABLE", 0);
    } catch (IOException failure) {
      return new Result(null, "NETWORK_ERROR", 0);
    } catch (IllegalArgumentException failure) {
      return new Result(null, "DESTINATION_BLOCKED", 0);
    }
  }

  private static int remaining(long deadline, int maximum) throws java.net.SocketTimeoutException {
    long milliseconds = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
    if (milliseconds <= 0) throw new java.net.SocketTimeoutException("Webhook deadline elapsed");
    return (int) Math.min(maximum, Math.max(1, milliseconds));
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
