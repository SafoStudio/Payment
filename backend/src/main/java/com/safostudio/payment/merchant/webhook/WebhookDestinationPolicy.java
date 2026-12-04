package com.safostudio.payment.merchant.webhook;

import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Every address is checked, then the transport connects to a pinned address, never resolving again.
 */
@Component
public final class WebhookDestinationPolicy implements AutoCloseable {
  private final Set<String> loopbackOrigins;
  private final Function<String, InetAddress[]> resolver;
  private final java.util.concurrent.ThreadPoolExecutor dns =
      new java.util.concurrent.ThreadPoolExecutor(
          2,
          2,
          0,
          TimeUnit.MILLISECONDS,
          new java.util.concurrent.ArrayBlockingQueue<>(2),
          Thread.ofPlatform().daemon().name("merchant-webhook-dns-", 0).factory(),
          new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

  @Autowired
  public WebhookDestinationPolicy(
      @Value("${payment.merchant.webhooks.sandbox-loopback-origins:}") String origins) {
    this(
        origins,
        host -> {
          try {
            return InetAddress.getAllByName(host);
          } catch (UnknownHostException invalid) {
            throw new IllegalArgumentException("Destination DNS unavailable");
          }
        });
  }

  WebhookDestinationPolicy(String origins, Function<String, InetAddress[]> resolver) {
    this.loopbackOrigins =
        Arrays.stream(origins.split(","))
            .map(String::strip)
            .filter(s -> !s.isEmpty())
            .collect(Collectors.toUnmodifiableSet());
    this.resolver = resolver;
    for (var origin : loopbackOrigins) {
      var uri = URI.create(origin);
      if (!"http".equals(uri.getScheme())
          || !"127.0.0.1".equals(uri.getHost())
          || uri.getPort() < 1
          || uri.getRawUserInfo() != null
          || uri.getRawQuery() != null
          || uri.getRawFragment() != null
          || !uri.getRawPath().isEmpty())
        throw new IllegalArgumentException(
            "Only exact loopback HTTP origins may be configured for sandbox demos");
    }
  }

  public record Target(URI uri, List<InetAddress> addresses, int port, boolean tls) {}

  public Target resolve(String destination, Environment environment) {
    if (destination == null
        || destination.length() > 2048
        || !destination.chars().allMatch(c -> c > 32 && c < 127)) throw new Blocked();
    URI uri;
    try {
      uri = URI.create(destination);
    } catch (IllegalArgumentException invalid) {
      throw new Blocked();
    }
    if (uri.getHost() == null
        || uri.getRawUserInfo() != null
        || uri.getRawFragment() != null
        || uri.getRawQuery() != null
        || uri.getHost().endsWith(".")) throw new Blocked();
    var origin = uri.getScheme() + "://" + uri.getRawAuthority();
    boolean local =
        environment == Environment.SANDBOX
            && loopbackOrigins.contains(origin)
            && "127.0.0.1".equals(uri.getHost());
    boolean tls = "https".equals(uri.getScheme());
    if (!local && (!tls || uri.getPort() != -1 && uri.getPort() != 443)) throw new Blocked();
    java.util.concurrent.Future<InetAddress[]> future;
    try {
      future = dns.submit(() -> resolver.apply(uri.getHost()));
    } catch (java.util.concurrent.RejectedExecutionException busy) {
      throw new DnsUnavailable();
    }
    InetAddress[] addresses;
    try {
      addresses = future.get(2, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new DnsUnavailable();
    } catch (Exception unavailable) {
      throw new DnsUnavailable();
    } finally {
      future.cancel(true);
      dns.remove((Runnable) future);
    }
    if (addresses == null || addresses.length == 0 || addresses.length > 16) throw new Blocked();
    for (var address : addresses) {
      if (address == null
          || (local
              ? !Arrays.equals(address.getAddress(), new byte[] {127, 0, 0, 1})
              : !publicAddress(address))) throw new Blocked();
    }
    return new Target(uri, List.of(addresses), local ? uri.getPort() : 443, tls);
  }

  static boolean publicAddress(InetAddress address) {
    if (address.isAnyLocalAddress()
        || address.isLoopbackAddress()
        || address.isLinkLocalAddress()
        || address.isSiteLocalAddress()
        || address.isMulticastAddress()) return false;
    byte[] raw = address.getAddress();
    int a = raw[0] & 255, b = raw[1] & 255;
    if (raw.length == 4) {
      int c = raw[2] & 255;
      return a != 0
          && a != 10
          && a != 127
          && a < 224
          && !(a == 100 && b >= 64 && b <= 127)
          && !(a == 169 && b == 254)
          && !(a == 172 && b >= 16 && b <= 31)
          && !(a == 192 && (b == 168 || b == 0 || b == 88 && c == 99))
          && !(a == 198 && (b == 18 || b == 19 || b == 51 && c == 100))
          && !(a == 203 && b == 0 && c == 113);
    }
    // Only native global unicast; no ULA/link-local/NAT64/6to4/Teredo/translation or documentation
    // ranges.
    return raw.length == 16
        && !(a == 0x3f && (b == 0xfe || b == 0xff && (raw[2] & 0xf0) == 0))
        && (a & 0xe0) == 0x20
        && !(a == 0x20 && b == 0x02)
        && !(a == 0x20
            && b == 0x01
            && ((raw[2] & 0xfe) == 0 || ((raw[2] & 255) == 0x0d && (raw[3] & 255) == 0xb8)));
  }

  public static final class Blocked extends IllegalArgumentException {
    public Blocked() {
      super("Webhook destination is not allowed");
    }
  }

  public static final class DnsUnavailable extends RuntimeException {
    public DnsUnavailable() {
      super("Webhook DNS unavailable");
    }
  }

  @Override
  @jakarta.annotation.PreDestroy
  public void close() {
    dns.shutdownNow();
  }
}
