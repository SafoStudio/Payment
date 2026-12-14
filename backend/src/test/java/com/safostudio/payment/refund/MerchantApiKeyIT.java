package com.safostudio.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.safostudio.payment.merchant.domain.ApiKeyToken;
import com.safostudio.payment.merchant.service.ApiKeyAuthentication;
import com.safostudio.payment.merchant.service.ApiKeys;
import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContexts;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;

/** Reuses a real captured/funded payment, runtime-role RLS, and the actual HTTP security chains. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.config.location=classpath:application-access-test.yaml",
      "spring.datasource.hikari.maximum-pool-size=4"
    })
class MerchantApiKeyIT extends RefundFixture {
  @Autowired ApiKeys keys;
  @Autowired ApiKeyAuthentication authentication;

  @Value("${local.server.port}")
  int port;

  private final HttpClient http = HttpClient.newHttpClient();

  @Test
  void bearerReadsOnlyItsOrganizationsSafePaymentAndRefundFields() throws Exception {
    var refund = request("merchant-read", "10");
    var key = issue(List.of("org:payment:read", "org:refund:read"));
    var response = get("/payments/" + payment, key.secret());
    assertEquals(200, response.statusCode(), response.body());
    assertTrue(response.body().contains(payment.toString()));
    assertTrue(response.body().contains("SUCCEEDED"));
    assertFalse(response.body().contains(root.toString()));
    assertFalse(response.body().contains(binding.toString()));
    assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
    var refunds = get("/payments/" + payment + "/refunds", key.secret());
    assertEquals(200, refunds.statusCode(), refunds.body());
    assertTrue(refunds.body().contains(refund.toString()));
    assertFalse(refunds.body().contains("lastErrorCode"));
    var other = tenant(alice, otherOrg, OrganizationRole.OWNER, Environment.SANDBOX);
    var foreign =
        ExecutionContexts.call(
            other, () -> keys.issue("B", List.of("org:payment:read", "org:refund:read"), expiry()));
    assertEquals(404, get("/payments/" + payment, foreign.secret()).statusCode());
    assertEquals(404, get("/payments/" + payment + "/refunds", foreign.secret()).statusCode());
    assertTrue(
        ExecutionContexts.call(other, keys::list).stream()
            .noneMatch(k -> k.id().equals(key.key().id())));
    assertFalse(ExecutionContexts.call(other, () -> keys.revoke(key.key().id())));
    assertThrows(
        BusinessException.class,
        () -> ExecutionContexts.call(other, () -> keys.rotate(key.key().id(), expiry())));
    assertEquals(200, get("/payments/" + payment, key.secret()).statusCode());
  }

  @Test
  void scopeTamperingCookieAndBasicCannotBypassBearerPolicy() throws Exception {
    var key = issue(List.of("org:payment:read"));
    assertEquals(403, get("/payments/" + payment + "/refunds", key.secret()).statusCode());
    assertEquals(401, get("/payments/" + payment, null).statusCode());
    assertEquals(
        401,
        send(HttpRequest.newBuilder(url("/payments/" + payment))
                .header("Cookie", "JSESSIONID=fake"))
            .statusCode());
    assertEquals(
        401,
        send(HttpRequest.newBuilder(url("/payments/" + payment))
                .header("Authorization", "Basic Zm9vOmJhcg=="))
            .statusCode());
    assertEquals(
        400,
        send(HttpRequest.newBuilder(url("/payments/" + payment))
                .header("Authorization", "Bearer " + key.secret())
                .header("X-Organization-Id", otherOrg.toString()))
            .statusCode());
    assertEquals(
        400,
        send(HttpRequest.newBuilder(url("/payments/" + payment))
                .header("Authorization", "Bearer " + key.secret())
                .header("X-Environment", "LIVE"))
            .statusCode());
    assertEquals(401, get("/payments/" + payment, ApiKeyToken.generate().secret()).statusCode());
    assertEquals(400, get("/payments/invalid-id", key.secret()).statusCode());
    var actor = authentication.authenticate(key.secret(), "scope-test");
    var forged =
        new ExecutionContext(
            actor.scope(),
            actor.actor(),
            actor.actorId(),
            null,
            0,
            org,
            null,
            Environment.SANDBOX,
            Set.of("org:payment:read", "org:refund:read", "org:api_key:write"),
            actor.authorizationVersion(),
            "forged-scopes",
            null,
            null,
            null,
            null,
            null);
    assertTrue(
        ExecutionContexts.call(forged, () -> refunds.forPayment(payment, null, 50).items())
            .isEmpty());
    assertThrows(
        AccessDeniedException.class,
        () -> ExecutionContexts.call(forged, () -> keys.revoke(key.key().id())));
    assertThrows(
        DataAccessException.class,
        () -> ExecutionContexts.call(forged, () -> refunds.request(command("forged", "1"))));
  }

  @Test
  void revokeImmediatelyInvalidatesAuthenticationAndPreviouslyResolvedRlsContexts()
      throws Exception {
    var key = issue(List.of("org:payment:read"));
    var stale = authentication.authenticate(key.secret(), "before-revoke");
    assertTrue(ExecutionContexts.call(stale, () -> payments.status(payment)).isPresent());
    assertTrue(ExecutionContexts.call(tenant, () -> keys.revoke(key.key().id())));
    assertTrue(ExecutionContexts.call(tenant, () -> keys.revoke(key.key().id())));
    assertTrue(ExecutionContexts.call(stale, () -> payments.status(payment)).isEmpty());
    assertEquals(401, get("/payments/" + payment, key.secret()).statusCode());
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM audit_log WHERE subject_id=? AND action='MERCHANT_API_KEY_REVOKED'",
                Long.class,
                key.key().id()));
  }

  @Test
  void rotationIsAtomicAndConcurrentAttemptsHaveOneWinner() throws Exception {
    var key = issue(List.of("org:payment:read"));
    var stale = authentication.authenticate(key.secret(), "before-rotate");
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var futures = new java.util.ArrayList<java.util.concurrent.Future<ApiKeys.Issued>>();
      for (int i = 0; i < 2; i++)
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  try {
                    return ExecutionContexts.call(
                        tenant, () -> keys.rotate(key.key().id(), expiry()));
                  } catch (BusinessException conflict) {
                    return null;
                  }
                }));
      start.countDown();
      var winners = new java.util.ArrayList<ApiKeys.Issued>();
      for (var future : futures) {
        var result = future.get(20, TimeUnit.SECONDS);
        if (result != null) winners.add(result);
      }
      assertEquals(1, winners.size());
      var replacement = winners.getFirst();
      assertNotEquals(key.secret(), replacement.secret());
      assertEquals(key.key().scopes(), replacement.key().scopes());
      assertEquals(401, get("/payments/" + payment, key.secret()).statusCode());
      assertEquals(200, get("/payments/" + payment, replacement.secret()).statusCode());
      assertTrue(ExecutionContexts.call(stale, () -> payments.status(payment)).isEmpty());
      assertEquals(
          replacement.key().id(),
          ownerJdbc()
              .queryForObject(
                  "SELECT replaced_by FROM merchant_api_keys WHERE id=?",
                  UUID.class,
                  key.key().id()));
    }
  }

  @Test
  void organizationSuspensionDisablesKeysButKeysAreOwnedByOrganizationNotIssuingUser()
      throws Exception {
    ownerJdbc()
        .update(
            "UPDATE organization_memberships SET role='DEVELOPER' WHERE organization_id=? AND user_id=?",
            org,
            bob);
    var developer = tenant(bob, org, OrganizationRole.DEVELOPER, Environment.SANDBOX);
    var key =
        ExecutionContexts.call(
            developer,
            () -> keys.issue("Organization integration", List.of("org:payment:read"), expiry()));
    var stale = authentication.authenticate(key.secret(), "before-suspension");
    ownerJdbc()
        .update("UPDATE users SET status='BLOCKED',auth_version=auth_version+1 WHERE id=?", bob);
    assertEquals(200, get("/payments/" + payment, key.secret()).statusCode());
    ownerJdbc().update("UPDATE organizations SET status='SUSPENDED' WHERE id=?", org);
    assertEquals(401, get("/payments/" + payment, key.secret()).statusCode());
    assertTrue(ExecutionContexts.call(stale, () -> payments.status(payment)).isEmpty());
  }

  @Test
  void expiredKeysAndExhaustedRateBucketsFailClosed() throws Exception {
    var expired = ApiKeyToken.generate();
    ownerJdbc()
        .update(
            "INSERT INTO merchant_api_keys(id,organization_id,environment,label,public_prefix,secret_hash,scopes,created_by,expires_at) VALUES(?,?,'SANDBOX','expired',?,?,ARRAY['org:payment:read'],?,now()-interval '1 second')",
            expired.id(),
            org,
            expired.prefix(),
            expired.hash(),
            alice);
    assertThrows(
        BadCredentialsException.class,
        () -> authentication.authenticate(expired.secret(), "expired"));
    var key = issue(List.of("org:payment:read"));
    // Retry across a minute boundary rather than relying on wall-clock timing.
    for (int attempt = 0; attempt < 3; attempt++) {
      ownerJdbc()
          .update(
              "UPDATE merchant_api_keys SET rate_window=date_trunc('minute',clock_timestamp()),rate_count=120 WHERE id=?",
              key.key().id());
      var response = get("/payments/" + payment, key.secret());
      if (response.statusCode() == 429) {
        assertEquals("60", response.headers().firstValue("Retry-After").orElseThrow());
        assertFalse(response.body().contains(key.secret()));
        return;
      }
      assertEquals(200, response.statusCode(), response.body());
    }
    fail("Expected rate limit on an exhausted current bucket");
  }

  @Test
  void metadataNeverContainsSecretAndRuntimeCannotReadHashesOrMutatePolicies() {
    var key = issue(List.of("org:payment:read"));
    var token = ApiKeyToken.parse(key.secret());
    assertEquals(
        token.hash(),
        ownerJdbc()
            .queryForObject(
                "SELECT secret_hash FROM merchant_api_keys WHERE id=?", String.class, token.id()));
    var listed = ExecutionContexts.call(tenant, keys::list).toString();
    assertFalse(listed.contains(key.secret()));
    assertFalse(listed.contains(token.hash()));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.read(
                tenant, () -> runtime.queryForList("SELECT secret_hash FROM merchant_api_keys")));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                tenant,
                () ->
                    runtime.update(
                        "UPDATE merchant_api_keys SET scopes=ARRAY['org:refund:request'] WHERE id=?",
                        token.id())));
    assertThrows(
        DataAccessException.class,
        () ->
            tx.read(
                tenant,
                () -> runtime.queryForObject("SELECT merchant_api_key_manager()", UUID.class)));
    assertThrows(
        BusinessException.class,
        () ->
            ExecutionContexts.call(
                tenant, () -> keys.issue("write", List.of("org:payment:create"), expiry())));
    assertThrows(
        BusinessException.class,
        () ->
            ExecutionContexts.call(
                tenant, () -> keys.issue("refund-only", List.of("org:refund:read"), expiry())));
    assertThrows(
        BusinessException.class,
        () ->
            ExecutionContexts.call(
                tenant, () -> keys.issue("expired", List.of("org:payment:read"), Instant.EPOCH)));
    assertThrows(
        DataAccessException.class,
        () ->
            ownerJdbc()
                .update(
                    "UPDATE merchant_api_keys SET secret_hash=? WHERE id=?",
                    "0".repeat(64),
                    token.id()));
    assertThrows(
        DataAccessException.class,
        () -> ownerJdbc().update("DELETE FROM merchant_api_keys WHERE id=?", token.id()));
  }

  @Test
  void developerCanManageKeysButViewerAndForgedFinancePermissionsCannot() {
    ownerJdbc()
        .update(
            "UPDATE organization_memberships SET role='DEVELOPER' WHERE organization_id=? AND user_id=?",
            org,
            bob);
    var developer = tenant(bob, org, OrganizationRole.DEVELOPER, Environment.SANDBOX);
    var key =
        ExecutionContexts.call(
            developer, () -> keys.issue("Developer", List.of("org:payment:read"), expiry()));
    assertTrue(ExecutionContexts.call(developer, () -> keys.revoke(key.key().id())));
    ownerJdbc()
        .update(
            "UPDATE organization_memberships SET role='VIEWER' WHERE organization_id=? AND user_id=?",
            org,
            bob);
    var viewer = tenant(bob, org, OrganizationRole.VIEWER, Environment.SANDBOX);
    assertThrows(AccessDeniedException.class, () -> ExecutionContexts.call(viewer, keys::list));
    var forged = tenant(bob, org, OrganizationRole.OWNER, Environment.SANDBOX);
    var token = ApiKeyToken.generate();
    assertThrows(
        DataAccessException.class,
        () ->
            tx.write(
                forged,
                () ->
                    runtime.queryForObject(
                        "SELECT merchant_api_key_issue(?,?,?, ?,ARRAY['org:payment:read'],now()+interval '1 day')",
                        UUID.class,
                        token.id(),
                        "Forged manager",
                        token.prefix(),
                        token.hash())));
  }

  @Test
  void issuanceAndItsAuditRollbackTogetherAndUsageRecordsMachineProvenance() {
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.write(
                tenant,
                () -> {
                  keys.issue("Rolled back", List.of("org:payment:read"), expiry());
                  throw new IllegalStateException("rollback");
                }));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM merchant_api_keys WHERE organization_id=?", Long.class, org));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM audit_log WHERE organization_id=? AND action='MERCHANT_API_KEY_ISSUED'",
                Long.class,
                org));
    var key = issue(List.of("org:payment:read"));
    var identity = authentication.authenticate(key.secret(), "usage-provenance");
    assertEquals(ExecutionContext.Actor.API_KEY, identity.actor());
    assertEquals(key.key().id(), identity.actorId());
    assertTrue(
        ExecutionContexts.call(tenant, keys::list).stream()
            .anyMatch(k -> k.id().equals(identity.actorId()) && k.lastUsedAt() != null));
    assertEquals(
        1L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM audit_log WHERE actor_kind='API_KEY' AND actor_id=? AND correlation_id='usage-provenance' AND action='MERCHANT_API_KEY_USED'",
                Long.class,
                identity.actorId()));
  }

  @Test
  void keyHistoryIsPaginatedAndTheCursorCannotBeReusedInAnotherOrganization() {
    for (int i = 0; i < 51; i++) issue(List.of("org:payment:read"));
    var first = ExecutionContexts.call(tenant, () -> keys.page(null));
    assertEquals(50, first.items().size());
    assertTrue(first.hasMore());
    var second = ExecutionContexts.call(tenant, () -> keys.page(first.nextCursor()));
    assertEquals(1, second.items().size());
    assertFalse(second.hasMore());
    assertTrue(
        first.items().stream().noneMatch(k -> k.id().equals(second.items().getFirst().id())));
    var foreign = tenant(alice, otherOrg, OrganizationRole.OWNER, Environment.SANDBOX);
    assertThrows(
        BusinessException.class,
        () -> ExecutionContexts.call(foreign, () -> keys.page(first.nextCursor())));
  }

  @Test
  void financeCannotManageKeysAndStaleMembershipCannotIssueThem() {
    var financeUser = tenant(bob, org, OrganizationRole.FINANCE, Environment.SANDBOX);
    assertThrows(
        AccessDeniedException.class, () -> ExecutionContexts.call(financeUser, keys::list));
    assertThrows(
        AccessDeniedException.class,
        () ->
            ExecutionContexts.call(
                financeUser, () -> keys.issue("finance", List.of("org:payment:read"), expiry())));
    ownerJdbc()
        .update(
            "UPDATE organization_memberships SET version=version+1 WHERE organization_id=? AND user_id=?",
            org,
            alice);
    assertThrows(AccessDeniedException.class, () -> issue(List.of("org:payment:read")));
    assertEquals(
        0L,
        ownerJdbc()
            .queryForObject(
                "SELECT count(*) FROM merchant_api_keys WHERE organization_id=?", Long.class, org));
  }

  private ApiKeys.Issued issue(List<String> scopes) {
    return ExecutionContexts.call(tenant, () -> keys.issue("Server integration", scopes, expiry()));
  }

  private Instant expiry() {
    return Instant.now().plus(90, ChronoUnit.DAYS);
  }

  private URI url(String path) {
    return URI.create("http://127.0.0.1:" + port + "/api/v1" + path);
  }

  private HttpResponse<String> get(String path, String secret) throws Exception {
    var builder = HttpRequest.newBuilder(url(path));
    if (secret != null) builder.header("Authorization", "Bearer " + secret);
    return send(builder);
  }

  private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
    return http.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
  }
}
