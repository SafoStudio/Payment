package com.safostudio.payment.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.safostudio.payment.provider.crypto.CryptoService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Real opt-in servlet/security chain and signed intake, with current DB authorization. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "spring.config.location=classpath:application-access-test.yaml")
@ActiveProfiles("access-test")
class MockWebhookEndpointIT {
  static final UUID ENTITY = UUID.randomUUID(),
      ACCOUNT = UUID.randomUUID(),
      SERVICE = UUID.randomUUID(),
      GRANT = UUID.randomUUID();
  static final String SECRET = "http-endpoint-demo-signing-secret-12345678901234567890";

  @Value("${local.server.port}")
  int port;

  @Value("${spring.flyway.url}")
  String database;

  @Value("${spring.flyway.user}")
  String ownerUser;

  @Value("${spring.flyway.password}")
  String ownerPassword;

  @Autowired CryptoService crypto;

  @DynamicPropertySource
  static void binding(DynamicPropertyRegistry properties) {
    properties.add("payment.mock-webhooks.enabled", () -> "true");
    properties.add("payment.mock-webhooks.bindings[0].account-id", ACCOUNT::toString);
    properties.add("payment.mock-webhooks.bindings[0].provider", () -> "atlas-card");
    properties.add("payment.mock-webhooks.bindings[0].platform-entity-id", ENTITY::toString);
    properties.add("payment.mock-webhooks.bindings[0].service-id", SERVICE::toString);
    properties.add("payment.mock-webhooks.bindings[0].grant-id", GRANT::toString);
    properties.add("payment.mock-webhooks.bindings[0].grant-version", () -> "0");
  }

  @Test
  void signedEndpointEnforcesBoundsTrustedBindingSignatureDedupAndCurrentGrant() throws Exception {
    var owner = new JdbcTemplate(new DriverManagerDataSource(database, ownerUser, ownerPassword));
    owner.update("INSERT INTO platform_entities(id,name) VALUES(?,'Mock endpoint test')", ENTITY);
    owner.update(
        "INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region) VALUES(?,?,'SANDBOX','10000000-0000-0000-0000-000000000011',true,'LOCAL')",
        ACCOUNT,
        ENTITY);
    owner.update(
        "INSERT INTO service_grants(id,scope_kind,scope_id,platform_entity_id,environment,service_id,permissions,expires_at) VALUES(?,'PLATFORM',?,?,'SANDBOX',?,ARRAY['platform:provider_event:ingest','platform:provider_event:process'],clock_timestamp()+interval '1 hour')",
        GRANT,
        ENTITY,
        ENTITY,
        SERVICE);
    var encrypted = crypto.encrypt(SECRET, ENTITY + "/SANDBOX/" + ACCOUNT + "/webhook_secret");
    owner.update(
        "INSERT INTO provider_credentials(platform_entity_id,environment,provider_account_id,credential_key,ciphertext,key_version) VALUES(?,'SANDBOX',?,'webhook_secret',?,?)",
        ENTITY,
        ACCOUNT,
        encrypted.ciphertext(),
        encrypted.keyVersion());
    String body =
        "{\"eventId\":\"endpoint-event\",\"accountId\":\""
            + ACCOUNT
            + "\",\"provider\":\"atlas-card\",\"operationId\":\""
            + UUID.randomUUID()
            + "\",\"kind\":\"SALE\",\"reference\":\"remote\",\"outcome\":\"CONFIRMED_SUCCESS\",\"code\":null}";
    assertEquals(404, send(UUID.randomUUID(), body, body).statusCode());
    assertEquals(413, send(ACCOUNT, "x".repeat(65537), body).statusCode());
    assertEquals(413, send(ACCOUNT, "x".repeat(65537), body, true).statusCode());
    assertEquals(401, send(ACCOUNT, body + " ", body).statusCode());
    assertEquals(
        0,
        owner.queryForObject(
            "SELECT count(*) FROM provider_event_inbox WHERE provider_account_id=?",
            Integer.class,
            ACCOUNT));
    // Unknown operation is durable but asks for redelivery; it does not authenticate with cookies.
    assertEquals(503, send(ACCOUNT, body, body).statusCode());
    assertEquals(503, send(ACCOUNT, body, body).statusCode());
    assertEquals(
        1,
        owner.queryForObject(
            "SELECT count(*) FROM provider_event_inbox WHERE provider_account_id=?",
            Integer.class,
            ACCOUNT));
    assertEquals(
        2L,
        owner.queryForObject(
            "SELECT delivery_count FROM provider_event_inbox WHERE provider_account_id=?",
            Long.class,
            ACCOUNT));
    owner.update("UPDATE service_grants SET revoked_at=clock_timestamp() WHERE id=?", GRANT);
    var revoked = send(ACCOUNT, body, body);
    assertEquals(503, revoked.statusCode());
    assertFalse(revoked.body().contains(SECRET));
    assertEquals(
        2L,
        owner.queryForObject(
            "SELECT delivery_count FROM provider_event_inbox WHERE provider_account_id=?",
            Long.class,
            ACCOUNT));
  }

  private HttpResponse<String> send(UUID account, String body, String signed) throws Exception {
    return send(account, body, signed, false);
  }

  private HttpResponse<String> send(UUID account, String body, String signed, boolean chunked)
      throws Exception {
    long timestamp = System.currentTimeMillis() / 1000;
    var mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    mac.update((timestamp + ".atlas-card." + ACCOUNT + ".").getBytes(StandardCharsets.UTF_8));
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/webhooks/mock/" + account))
            .header("Content-Type", "application/json")
            .header("X-Mock-Account", ACCOUNT.toString())
            .header("X-Mock-Provider", "atlas-card")
            .header("X-Mock-Timestamp", Long.toString(timestamp))
            .header(
                "X-Mock-Signature",
                "v1="
                    + HexFormat.of()
                        .formatHex(mac.doFinal(signed.getBytes(StandardCharsets.UTF_8))))
            .POST(
                chunked
                    ? HttpRequest.BodyPublishers.ofInputStream(
                        () ->
                            new java.io.ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)))
                    : HttpRequest.BodyPublishers.ofString(body))
            .build();
    return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
  }
}
