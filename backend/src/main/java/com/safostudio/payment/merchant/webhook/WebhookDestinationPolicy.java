package com.safostudio.payment.merchant.webhook;

import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
      if (!validLoopbackOrigin(uri)) throw invalidConfiguredOrigin();
    }
  }

  private static boolean validLoopbackOrigin(URI uri) {
    return "http".equals(uri.getScheme())
        && "127.0.0.1".equals(uri.getHost())
        && uri.getPort() >= 1
        && uri.getRawUserInfo() == null
        && uri.getRawQuery() == null
        && uri.getRawFragment() == null
        && uri.getRawPath().isEmpty();
  }

  private static IllegalArgumentException invalidConfiguredOrigin() {
    return new IllegalArgumentException(
        "Only exact loopback HTTP origins may be configured for sandbox demos");
  }

  public record Target(URI uri, List<InetAddress> addresses, int port, boolean tls) {}

  public Target resolve(String destination, Environment environment) {
    URI uri = parseDestination(destination);
    var origin = uri.getScheme() + "://" + uri.getRawAuthority();
    boolean local = isConfiguredLoopback(uri, origin, environment);
    boolean tls = "https".equals(uri.getScheme());
    validateProtocolAndPort(local, tls, uri.getPort());
    InetAddress[] addresses = resolveAddresses(uri.getHost());
    validateAddresses(addresses, local);
    return new Target(uri, List.of(addresses), local ? uri.getPort() : 443, tls);
  }

  private static URI parseDestination(String destination) {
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
    return uri;
  }

  private boolean isConfiguredLoopback(URI uri, String origin, Environment environment) {
    return environment == Environment.SANDBOX
        && loopbackOrigins.contains(origin)
        && "127.0.0.1".equals(uri.getHost());
  }

  private static void validateProtocolAndPort(boolean local, boolean tls, int port) {
    if (!local && (!tls || port != -1 && port != 443)) throw new Blocked();
  }

  private InetAddress[] resolveAddresses(String host) {
    java.util.concurrent.Future<InetAddress[]> future;
    try {
      future = dns.submit(() -> resolver.apply(host));
    } catch (java.util.concurrent.RejectedExecutionException busy) {
      throw new DnsUnavailable();
    }
    try {
      return future.get(2, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new DnsUnavailable();
    } catch (ExecutionException | TimeoutException unavailable) {
      throw new DnsUnavailable();
    } finally {
      future.cancel(true);
      dns.remove((Runnable) future);
    }
  }

  private static void validateAddresses(InetAddress[] addresses, boolean local) {
    if (addresses == null || addresses.length == 0 || addresses.length > 16) throw new Blocked();
    for (var address : addresses) {
      if (!allowedAddress(address, local)) throw new Blocked();
    }
  }

  private static boolean allowedAddress(InetAddress address, boolean local) {
    if (address == null) return false;
    return local ? isExactLoopback(address) : publicAddress(address);
  }

  private static boolean isExactLoopback(InetAddress address) {
    return Arrays.equals(address.getAddress(), new byte[] {127, 0, 0, 1});
  }

  static boolean publicAddress(InetAddress address) {
    byte[] raw = address.getAddress();
    if (isSpecialAddress(address)) return false;
    if (raw.length == 4) return publicIpv4(raw);
    // Only native global unicast; no ULA/link-local/NAT64/6to4/Teredo/translation or documentation
    // ranges.
    return raw.length == 16 && publicIpv6(raw);
  }

  private static boolean isSpecialAddress(InetAddress address) {
    return address.isAnyLocalAddress()
        || address.isLoopbackAddress()
        || address.isLinkLocalAddress()
        || address.isSiteLocalAddress()
        || address.isMulticastAddress();
  }

  private static boolean publicIpv4(byte[] raw) {
    int a = raw[0] & 255;
    int b = raw[1] & 255;
    int c = raw[2] & 255;
    return a != 0
        && a != 10
        && a != 127
        && a < 224
        && outsideRange(b, 64, 127, a == 100)
        && !(a == 169 && b == 254)
        && outsideRange(b, 16, 31, a == 172)
        && !(a == 192 && (b == 168 || b == 0 || b == 88 && c == 99))
        && !(a == 198 && (b == 18 || b == 19 || b == 51 && c == 100))
        && !(a == 203 && b == 0 && c == 113);
  }

  private static boolean outsideRange(int value, int min, int max, boolean condition) {
    return !condition || value < min || value > max;
  }

  private static boolean publicIpv6(byte[] raw) {
    int a = raw[0] & 255;
    int b = raw[1] & 255;
    return nativeGlobalUnicast(a)
        && !ipv6TransitionOrSpecial(raw, a, b)
        && !ipv6DocumentationOrReserved(raw, a, b);
  }

  private static boolean nativeGlobalUnicast(int firstByte) {
    return (firstByte & 0xe0) == 0x20;
  }

  private static boolean ipv6TransitionOrSpecial(byte[] raw, int a, int b) {
    return a == 0x3f && (b == 0xfe || b == 0xff && (raw[2] & 0xf0) == 0) || a == 0x20 && b == 0x02;
  }

  private static boolean ipv6DocumentationOrReserved(byte[] raw, int a, int b) {
    return a == 0x20
        && b == 0x01
        && ((raw[2] & 0xfe) == 0 || ((raw[2] & 255) == 0x0d && (raw[3] & 255) == 0xb8));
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
