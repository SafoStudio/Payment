package com.safostudio.mockpsp;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class WebhookDelivery {
  private final MockStore store;
  private final HttpClient http;
  private final LongSupplier time;

  @Autowired
  public WebhookDelivery(MockStore store) {
    this(
        store,
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build(),
        System::currentTimeMillis);
  }

  WebhookDelivery(MockStore store, HttpClient http, LongSupplier time) {
    this.store = store;
    this.http = http;
    this.time = time;
  }

  @Scheduled(fixedDelay = 1000)
  public void tick() {
    store.advance(time.getAsLong());
    // Bound work per tick; failed delivery never blocks status or operation submission.
    for (int i = 0; i < 8; i++) {
      var delivery = store.claimDelivery(time.getAsLong());
      if (delivery == null) return;
      var account = store.deliveryAccount(delivery.accountId());
      boolean success = false;
      try {
        long timestamp = time.getAsLong() / 1000;
        byte[] body = delivery.body().getBytes(StandardCharsets.UTF_8);
        var request =
            HttpRequest.newBuilder(MockStore.localUrl(account.webhookUrl()))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("X-Mock-Provider", account.provider())
                .header("X-Mock-Account", account.id().toString())
                .header("X-Mock-Timestamp", Long.toString(timestamp))
                .header(
                    "X-Mock-Signature",
                    "v1="
                        + sign(
                            account.webhookSecret(),
                            timestamp,
                            account.provider(),
                            account.id().toString(),
                            body))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.discarding());
        success = response.statusCode() >= 200 && response.statusCode() < 300;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } catch (Exception ignored) {
        /* Persisted backoff, no credential or body logging. */
      }
      store.deliveryResult(delivery, success, time.getAsLong());
      if (Thread.currentThread().isInterrupted()) return;
    }
  }

  static String sign(String secret, long timestamp, String provider, String account, byte[] body) {
    try {
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      mac.update(
          (timestamp + "." + provider + "." + account + ".").getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(mac.doFinal(body));
    } catch (java.security.GeneralSecurityException failure) {
      throw new IllegalStateException("Mock signing unavailable");
    }
  }
}
