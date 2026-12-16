package com.safostudio.payment.organization;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safostudio.payment.organization.service.OrganizationAuthorization;
import com.safostudio.payment.organization.service.OrganizationService;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.user.auth.DatabaseUserDetailsService;
import com.safostudio.payment.user.auth.api.IdentityRequestLimiter;
import com.safostudio.payment.user.auth.service.IdentityTokenService;
import com.safostudio.payment.user.auth.service.IdentityTokenService.Purpose;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Real HTTP sessions and runtime app_user SQL against the payment_test database in the development
 * PostgreSQL container.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "spring.config.location=classpath:application-access-test.yaml")
@ActiveProfiles("access-test")
class OrganizationAccessIT {
  @Value("${spring.flyway.url}")
  private String DATABASE;

  @Value("${spring.flyway.user}")
  private String ownerUser;

  @Value("${spring.flyway.password}")
  private String ownerPassword;

  private static final String PASSWORD = "Access-test-password";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private static final String CURRENT =
      "{currentOrganization{organization{id} membership{role} permissions}}";

  @Value("${local.server.port}")
  int port;

  @Autowired PasswordEncoder passwords;
  @Autowired DatabaseUserDetailsService users;
  @Autowired OrganizationAuthorization authorization;
  @Autowired OrganizationService organizations;
  @Autowired IdentityTokenService identityTokens;
  @Autowired ExecutionTransactions transactions;
  @Autowired PlatformTransactionManager transactionManager;
  @Autowired JdbcTemplate runtime;

  // Authorization scenarios share one loopback address and exceed the production login budget.
  // Keep real authentication/session handling; request throttling is outside this suite's scope.
  @MockitoBean IdentityRequestLimiter requestLimiter;

  private UUID alice;
  private UUID bob;
  private UUID operator;
  private UUID a;
  private UUID b;
  private UUID viewer;
  private String aliceEmail;
  private String aliceSession;
  private String bobSession;
  private String operatorSession;

  @BeforeEach
  void fixture() throws Exception {
    alice = UUID.randomUUID();
    bob = UUID.randomUUID();
    operator = UUID.randomUUID();
    a = UUID.randomUUID();
    b = UUID.randomUUID();
    viewer = UUID.randomUUID();
    aliceEmail = alice + "@access.example";
    String hash = passwords.encode(PASSWORD);
    // Only fixture provisioning uses the migration owner. The application connects as app_user.
    try (var connection = owner()) {
      connection.setAutoCommit(false);
      for (UUID id : List.of(alice, bob, operator)) {
        sql(
            connection,
            """
            INSERT INTO users(id,email,first_name,last_name,status,password_hash,email_verified_at,created_at,updated_at)
            VALUES (?,?,'Access','Fixture','ACTIVE',?,now(),now(),now())
            """,
            id,
            id + "@access.example",
            hash);
      }
      sql(
          connection,
          "INSERT INTO platform_user_roles(user_id,role) VALUES (?,'PLATFORM_ADMIN')",
          operator);
      sql(
          connection,
          "INSERT INTO organizations(id,name,created_by) VALUES (?,?,?),(?,?,?)",
          a,
          "Access A " + a,
          alice,
          b,
          "Access B " + b,
          bob);
      sql(
          connection,
          """
          INSERT INTO organization_memberships(id,organization_id,user_id,role)
          VALUES (?,?,?,'OWNER'),(?,?,?,'OWNER'),(?,?,?,'VIEWER')
          """,
          UUID.randomUUID(),
          a,
          alice,
          UUID.randomUUID(),
          b,
          bob,
          viewer,
          b,
          alice);
      connection.commit();
    }
    aliceSession = login(alice);
    bobSession = login(bob);
    operatorSession = null;
  }

  @AfterEach
  void clearIdentity() {
    SecurityContextHolder.clearContext();
    assertNull(ExecutionContexts.current());
  }

  @Test
  void platformDirectoryReturnsTheSamePermissionsAsIndividualProfiles() throws Exception {
    operatorSession = login(operator);
    var first =
        successful(
                gql(
                    operatorSession,
                    "{users(filter:{platformRole:PLATFORM_ADMIN},limit:1){items{id permissions}}}",
                    null))
            .at("/users/items/0");
    var detail =
        successful(
            gql(
                operatorSession,
                "{user(id:\"" + first.path("id").asText() + "\"){permissions}}",
                null));
    assertTrue(first.path("permissions").toString().contains("platform:user:manage"));
    assertEquals(detail.at("/user/permissions"), first.path("permissions"));
  }

  @Test
  void profileEditsAndAdministrativeTransitionsRespectCredentialBoundaries() throws Exception {
    operatorSession = login(operator);
    var profile =
        successful(
            gql(
                aliceSession,
                "mutation{updateMe(input:{firstName:\"Edited\"}){firstName emailVerified}}",
                null));
    assertEquals("Edited", profile.at("/updateMe/firstName").asText());
    assertTrue(profile.at("/updateMe/emailVerified").asBoolean());
    var reset = identityTokens.issue(aliceEmail, Purpose.RESET_PASSWORD).orElseThrow();
    String block = "mutation{blockUser(id:\"" + alice + "\"){status}}";
    assertDenied(gql(bobSession, block, null));
    assertEquals(
        "BLOCKED", successful(gql(operatorSession, block, null)).at("/blockUser/status").asText());
    assertEquals(
        "ACTIVE",
        successful(
                gql(operatorSession, "mutation{activateUser(id:\"" + alice + "\"){status}}", null))
            .at("/activateUser/status")
            .asText());
    assertDenied(gql(aliceSession, "{me{id}}", null));
    assertThrows(
        com.safostudio.payment.shared.exception.BusinessException.class,
        () -> identityTokens.reset(reset.token(), "new-test-password"));
    successful(gql(login(alice), "{me{id}}", null));
    for (String field :
        List.of("status", "auth_version", "password_hash", "email_verified_at", "email")) {
      assertFalse(
          runtime.queryForObject(
              "SELECT has_column_privilege(current_user,'users',?,'UPDATE')", Boolean.class, field),
          field);
    }
  }

  @Test
  void administratorCanCreateEditAndDeleteAnUnverifiedProfile() throws Exception {
    operatorSession = login(operator);
    var created =
        successful(
                gql(
                    operatorSession,
                    "mutation{createUser(input:{email:\""
                        + UUID.randomUUID()
                        + "@access.example\",firstName:\"Test\",lastName:\"Profile\"}){id emailVerified}}",
                    null))
            .path("createUser");
    assertFalse(created.path("emailVerified").asBoolean());
    var id = created.path("id").asText();
    assertEquals(
        "Updated",
        successful(
                gql(
                    operatorSession,
                    "mutation{updateUser(id:\""
                        + id
                        + "\",input:{lastName:\"Updated\"}){lastName}}",
                    null))
            .at("/updateUser/lastName")
            .asText());
    assertEquals(
        "DELETED",
        successful(gql(operatorSession, "mutation{deleteUser(id:\"" + id + "\"){status}}", null))
            .at("/deleteUser/status")
            .asText());
  }

  @Test
  void removingAdminRoleTakesEffectInTheExistingBrowserSession() throws Exception {
    operatorSession = login(operator);
    successful(gql(operatorSession, "{users(limit:1){items{id}}}", null));
    ownerUpdate(
        "DELETE FROM platform_user_roles WHERE user_id=? AND role='PLATFORM_ADMIN'", operator);
    assertDenied(gql(operatorSession, "{users(limit:1){items{id}}}", null));
    assertDenied(gql(operatorSession, "mutation{blockUser(id:\"" + alice + "\"){status}}", null));
    var me = successful(gql(operatorSession, "{me{platformRoles permissions}}", null)).path("me");
    assertTrue(me.path("platformRoles").isEmpty());
    assertTrue(me.path("permissions").isEmpty());
  }

  @Test
  void rolesAreSelectedPerOrganizationAndPlatformAdminCannotImpersonateTenant() throws Exception {
    operatorSession = login(operator);
    var own = successful(gql(aliceSession, CURRENT, a));
    var other = successful(gql(aliceSession, CURRENT, b));
    assertEquals("OWNER", own.at("/currentOrganization/membership/role").asText());
    assertEquals("VIEWER", other.at("/currentOrganization/membership/role").asText());
    assertTrue(own.at("/currentOrganization/permissions").toString().contains("org:member:invite"));
    assertFalse(
        other.at("/currentOrganization/permissions").toString().contains("org:member:invite"));
    assertDenied(gql(aliceSession, "{users{items{id}}}", null));
    successful(gql(operatorSession, "{users{items{id}}}", null));
    assertDenied(gql(operatorSession, CURRENT, a));
    assertDenied(gql(operatorSession, "{users{items{id}}}", a));
  }

  @Test
  void rejectsMissingUnknownAndMalformedScopesWithoutLeakingMembership() throws Exception {
    operatorSession = login(operator);
    assertDenied(gql(aliceSession, CURRENT, null));
    assertEquals(
        gql(operatorSession, CURRENT, a).path("errors").get(0).path("message").asText(),
        gql(operatorSession, CURRENT, UUID.randomUUID())
            .path("errors")
            .get(0)
            .path("message")
            .asText());
    assertEquals(
        400,
        post(
                aliceSession,
                "/graphql",
                Map.of("query", CURRENT),
                Map.of("X-Organization-Id", "invalid"))
            .statusCode());
    assertEquals(
        400,
        post(
                aliceSession,
                "/graphql",
                Map.of("query", CURRENT),
                Map.of("X-Organization-Id", a.toString(), "X-Environment", "LIVE"))
            .statusCode());
    assertTrue(gql(aliceSession, "{wallets{id}}", null).has("errors"));
  }

  @Test
  void oversizedGraphQlBodiesAndHttpBatchesNeverReachResolvers() throws Exception {
    var oversized =
        post(
            aliceSession,
            "/graphql",
            Map.of("query", CURRENT, "variables", Map.of("padding", "x".repeat(65_536))),
            Map.of("X-Organization-Id", a.toString()));
    assertEquals(413, oversized.statusCode(), oversized.body());
    assertEquals("PAYLOAD_TOO_LARGE", JSON.readTree(oversized.body()).path("code").asText());

    var batch =
        post(
            aliceSession,
            "/graphql",
            List.of(Map.of("query", CURRENT), Map.of("query", CURRENT)),
            Map.of("X-Organization-Id", a.toString()));
    assertEquals(400, batch.statusCode(), batch.body());
    successful(gql(aliceSession, CURRENT, a));
  }

  @Test
  void graphQlLimitsRejectDeepExpandedAndAliasedOperationsBeforeSideEffects() throws Exception {
    String organizationName = "GraphQL request limit " + UUID.randomUUID();
    String aliased =
        IntStream.range(0, 17)
            .mapToObj(
                i ->
                    "change"
                        + i
                        + ":createOrganization(name:\""
                        + organizationName
                        + "\"){organization{id}}")
            .collect(Collectors.joining(" ", "mutation {", "}"));
    String deep = "{me{" + "nested{".repeat(12) + "id" + "}".repeat(14);
    String fragmentFields =
        IntStream.range(0, 20).mapToObj(i -> "field" + i + ":id").collect(Collectors.joining(" "));
    String expanded =
        "{me{" + "...Wide ".repeat(25) + "}} fragment Wide on User {" + fragmentFields + "}";

    for (String document : List.of(aliased, deep, expanded)) {
      var response = gql(aliceSession, document, null);
      assertEquals(
          "QUERY_LIMIT_EXCEEDED",
          response.at("/errors/0/extensions/code").asText(),
          response.toString());
    }
    assertEquals(0, count("SELECT count(*) FROM organizations WHERE name=?", organizationName));
  }

  @Test
  void routingMetricsAndSavedPaymentRouteRequireTheAppropriateOrganizationScope() throws Exception {
    var metrics = "{routingMetrics{accountId approvals declines submissions technicalErrors}}";
    var paymentRoute =
        "{paymentRouting(paymentId:\"%s\"){paymentId reason}}".formatted(UUID.randomUUID());
    assertTrue(successful(gql(aliceSession, metrics, a)).path("routingMetrics").isEmpty());
    assertTrue(successful(gql(aliceSession, paymentRoute, a)).path("paymentRouting").isNull());
    assertDenied(gql(aliceSession, metrics, b));
    assertDenied(gql(aliceSession, metrics, null));
    assertDenied(gql(aliceSession, paymentRoute, null));
  }

  @Test
  void browserCommandsRequireTheCsrfTokenForTheCurrentSession() throws Exception {
    var csrf = loadCsrf(aliceSession);
    var other = loadCsrf(bobSession);
    String name = "CSRF fixture " + UUID.randomUUID();
    var mutation =
        Map.of(
            "query", "mutation{createOrganization(name:\"%s\"){organization{id}}}".formatted(name));
    var missing = postRaw(csrf.session(), "/graphql", mutation, Map.of());
    var wrongSession =
        postRaw(csrf.session(), "/graphql", mutation, Map.of("X-CSRF-TOKEN", other.token()));
    var queryParameter =
        postRaw(csrf.session(), "/graphql?_csrf=" + csrf.token(), mutation, Map.of());
    var webauthn = postRaw(null, "/webauthn/authenticate/options", Map.of(), Map.of());
    for (var rejected : List.of(missing, wrongSession, queryParameter, webauthn)) {
      assertEquals(403, rejected.statusCode());
      assertEquals("1", rejected.headers().firstValue("X-CSRF-Rejected").orElseThrow());
    }
    assertEquals(0, count("SELECT count(*) FROM organizations WHERE name=?", name));

    var accepted =
        postRaw(csrf.session(), "/graphql", mutation, Map.of("X-CSRF-TOKEN", csrf.token()));
    assertEquals(200, accepted.statusCode());
    successful(JSON.readTree(accepted.body()));
    assertEquals(1, count("SELECT count(*) FROM organizations WHERE name=?", name));
  }

  @Test
  void signInRotatesTheCsrfTokenAlongWithTheSessionId() throws Exception {
    var guest = loadCsrf(null);
    var credentials = Map.of("email", alice + "@access.example", "password", PASSWORD);
    assertEquals(403, postRaw(guest.session(), "/auth/login", credentials, Map.of()).statusCode());

    var login =
        postRaw(guest.session(), "/auth/login", credentials, Map.of("X-CSRF-TOKEN", guest.token()));
    assertEquals(200, login.statusCode());
    var signedIn = responseSession(login).orElseThrow();
    assertNotEquals(guest.session(), signedIn);
    assertEquals(
        403,
        postRaw(signedIn, "/auth/logout", Map.of(), Map.of("X-CSRF-TOKEN", guest.token()))
            .statusCode());
    successful(gql(signedIn, CURRENT, a));
  }

  @Test
  void browserLogoutClearsTheCookieAndRevokesTheServerSession() throws Exception {
    successful(gql(aliceSession, CURRENT, a));

    var logout = post(aliceSession, "/auth/logout", Map.of(), Map.of());
    assertEquals(200, logout.statusCode());
    assertTrue(
        logout.headers().allValues("Set-Cookie").stream()
            .flatMap(header -> HttpCookie.parse(header).stream())
            .anyMatch(cookie -> cookie.getName().equals("JSESSIONID") && cookie.hasExpired()));
    assertDenied(gql(aliceSession, CURRENT, a));
  }

  @Test
  void onlyTheOwnerCanRevokeAPasskeyAndItsIdentifierStaysRevoked() throws Exception {
    var credential = addPasskey(alice);
    assertEquals(
        404, deletePasskey(bobSession, "/webauthn/credentials/" + credential).statusCode());
    assertEquals(403, deletePasskey(aliceSession, "/webauthn/register/" + credential).statusCode());
    assertEquals(
        1, count("SELECT count(*) FROM user_credentials WHERE credential_id=?", credential));

    var removed = deletePasskey(aliceSession, "/webauthn/credentials/" + credential);
    assertEquals(200, removed.statusCode(), removed.body());
    assertEquals(
        0, count("SELECT count(*) FROM user_credentials WHERE credential_id=?", credential));
    assertDenied(gql(aliceSession, CURRENT, a));
    var reinsert = assertThrows(SQLException.class, () -> insertPasskey(alice, credential));
    assertEquals("23514", reinsert.getSQLState());
    successful(gql(login(alice), CURRENT, a));
  }

  @Test
  void accountRecoveryRestoresPasswordAccessWithoutRemovingTheOnlyPasskey() throws Exception {
    var credential = addPasskey(alice);
    ownerUpdate("UPDATE users SET password_hash=NULL WHERE id=?", alice);
    var blocked = deletePasskey(aliceSession, "/webauthn/credentials/" + credential);
    assertEquals(400, blocked.statusCode(), blocked.body());
    assertTrue(blocked.body().contains("account recovery"));
    assertEquals(
        1, count("SELECT count(*) FROM user_credentials WHERE credential_id=?", credential));

    var recovery = identityTokens.issue(aliceEmail, Purpose.RESET_PASSWORD).orElseThrow();
    var recovered =
        post(
            null,
            "/auth/reset-password",
            Map.of("token", recovery.token(), "password", PASSWORD),
            Map.of());
    assertEquals(200, recovered.statusCode(), recovered.body());
    assertDenied(gql(aliceSession, CURRENT, a));
    var recoveredSession = login(alice);
    assertEquals(
        1, count("SELECT count(*) FROM user_credentials WHERE credential_id=?", credential));
    assertEquals(
        200, deletePasskey(recoveredSession, "/webauthn/credentials/" + credential).statusCode());
  }

  private String addPasskey(UUID user) throws Exception {
    var entity = webAuthnEntity(user);
    var credential = webAuthnEntity(UUID.randomUUID());
    ownerUpdate("INSERT INTO user_entities(id,name) VALUES(?,?)", entity, user + "@access.example");
    insertPasskey(user, credential);
    return credential;
  }

  private void insertPasskey(UUID user, String credential) throws Exception {
    ownerUpdate(
        """
        INSERT INTO user_credentials(credential_id,user_entity_user_id,public_key,signature_count,
          uv_initialized,backup_eligible,authenticator_transports,public_key_credential_type,backup_state,last_used,label)
        VALUES(?,?,?::bytea,0,true,false,'internal','public-key',false,clock_timestamp(),'Test passkey')
        """,
        credential,
        webAuthnEntity(user),
        new byte[] {1});
  }

  private static String webAuthnEntity(UUID id) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(id.toString().getBytes(StandardCharsets.UTF_8));
  }

  private HttpResponse<String> deletePasskey(String session, String path) throws Exception {
    var csrf = loadCsrf(session);
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(20))
            .header("Cookie", csrf.session())
            .header("X-CSRF-TOKEN", csrf.token())
            .DELETE()
            .build();
    return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void rejectsMixedMutationsIncludingAliasesAndFragmentsBeforeAnySideEffect() throws Exception {
    String name = "Must not exist " + UUID.randomUUID();
    String mixed =
        """
        mutation Mixed { first:createOrganization(name:"%s"){organization{id}} ...Tenant }
        fragment Tenant on Mutation {
          second:inviteOrganizationMember(email:"unused@access.example",role:VIEWER){id}
        }
        """
            .formatted(name);
    assertDenied(gql(aliceSession, mixed, null));
    assertDenied(gql(aliceSession, mixed, a));
    assertEquals(0, count("SELECT count(*) FROM organizations WHERE name=?", name));
    assertEquals(
        0, count("SELECT count(*) FROM organization_invitations WHERE organization_id=?", a));
  }

  @Test
  void membershipChangesRevokeExistingSessionAndCapturedServiceContext() throws Exception {
    var captured = resolve(aliceEmail, b);
    changeViewer("ADMIN", "ACTIVE", "0");
    assertTrue(
        successful(gql(aliceSession, CURRENT, b))
            .at("/currentOrganization/permissions")
            .toString()
            .contains("org:member:invite"));
    assertThrows(
        AccessDeniedException.class,
        () ->
            ExecutionContexts.call(captured, () -> organizations.current(b, Environment.SANDBOX)));
    changeViewer("ADMIN", "SUSPENDED", "1");
    assertDenied(gql(aliceSession, CURRENT, b));
    successful(gql(aliceSession, CURRENT, a));
  }

  @Test
  void organizationAndIdentityLifecycleAreRecheckedOnNextRequest() throws Exception {
    var captured = resolve(aliceEmail, a);
    for (String state : List.of("SUSPENDED", "CLOSED")) {
      ownerUpdate("UPDATE organizations SET status=?,version=version+1 WHERE id=?", state, a);
      successful(gql(aliceSession, CURRENT, a));
      assertDenied(
          gql(
              aliceSession,
              "mutation{inviteOrganizationMember(email:\"unused@access.example\",role:VIEWER){id}}",
              a));
    }
    ownerUpdate("UPDATE users SET status='BLOCKED',auth_version=auth_version+1 WHERE id=?", alice);
    assertDenied(gql(aliceSession, "{me{id}}", null));
    ownerUpdate("UPDATE users SET status='ACTIVE' WHERE id=?", alice);
    assertDenied(gql(aliceSession, CURRENT, b));
    assertThrows(
        AccessDeniedException.class,
        () ->
            ExecutionContexts.call(captured, () -> organizations.current(a, Environment.SANDBOX)));
  }

  @Test
  void concurrentRequestsInOneSessionKeepIndependentRolesOnReusedConnection() throws Exception {
    try (var pool = Executors.newFixedThreadPool(6)) {
      var tasks = new ArrayList<java.util.concurrent.Callable<JsonNode>>();
      for (int i = 0; i < 20; i++) {
        UUID selected = i % 2 == 0 ? a : b;
        tasks.add(() -> successful(gql(aliceSession, CURRENT, selected)));
      }
      var results = pool.invokeAll(tasks);
      for (int i = 0; i < results.size(); i++) {
        var result = results.get(i).get().path("currentOrganization");
        assertEquals((i % 2 == 0 ? a : b).toString(), result.at("/organization/id").asText());
        assertEquals(i % 2 == 0 ? "OWNER" : "VIEWER", result.at("/membership/role").asText());
      }
    }
  }

  @Test
  void serviceBoundaryRejectsWrongScopeWithoutDependingOnControllerAnnotations() {
    var scope = resolve(aliceEmail, a);
    assertThrows(AccessDeniedException.class, () -> organizations.members(a));
    assertThrows(
        AccessDeniedException.class,
        () -> ExecutionContexts.call(scope, () -> organizations.members(b)));
    assertThrows(
        AccessDeniedException.class,
        () -> ExecutionContexts.call(scope, () -> organizations.create("Wrong scope")));
    assertEquals(1, ExecutionContexts.call(scope, () -> organizations.members(a)).size());
  }

  @Test
  void rollbackAndConnectionReuseClearTenantAndNestedTransactionsCannotChangeIt() {
    var scopeA = resolve(aliceEmail, a);
    var scopeB = resolve(aliceEmail, b);
    assertThrows(
        IllegalStateException.class,
        () ->
            transactions.write(
                scopeA,
                () -> {
                  assertEquals(
                      a.toString(),
                      runtime.queryForObject(
                          "SELECT current_setting('app.organization_id')", String.class));
                  throw new IllegalStateException("rollback transaction");
                }));
    transactions.read(
        scopeB,
        () -> {
          assertEquals(
              b.toString(),
              runtime.queryForObject(
                  "SELECT current_setting('app.organization_id')", String.class));
          assertThrows(
              IllegalStateException.class,
              () -> transactions.read(scopeA, () -> organizations.members(a)));
          assertThrows(
              IllegalStateException.class,
              () -> ExecutionContexts.call(scopeA, () -> transactions.read(scopeA, () -> 1)));
          assertThrows(IllegalStateException.class, () -> transactions.write(scopeB, () -> 1));
          return null;
        });
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              assertEquals(
                  "",
                  runtime.queryForObject(
                      "SELECT current_setting('app.organization_id')", String.class));
              assertEquals(
                  0,
                  runtime.queryForObject(
                      "SELECT count(*) FROM organization_memberships", Integer.class));
              assertFalse(
                  runtime.queryForObject(
                      "SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE rolname=current_user",
                      Boolean.class));
            });
  }

  @Test
  void registrationValidatesInputAndCreatesOnlyIdentity() throws Exception {
    String email = UUID.randomUUID() + "@access.example";
    assertEquals(
        400,
        post(
                null,
                "/auth/register",
                Map.of(
                    "email",
                    email,
                    "password",
                    "short",
                    "firstName",
                    "Test",
                    "lastName",
                    "Identity"),
                Map.of())
            .statusCode());
    assertEquals(0, count("SELECT count(*) FROM users WHERE email=?", email));
    var response =
        post(
            null,
            "/auth/register",
            Map.of(
                "email", email, "password", PASSWORD, "firstName", "Test", "lastName", "Identity"),
            Map.of());
    assertEquals(201, response.statusCode(), response.body());
    UUID id = UUID.fromString(JSON.readTree(response.body()).path("userId").asText());
    assertEquals(
        0,
        count(
            "SELECT count(*) FROM information_schema.tables WHERE table_schema='public' AND table_name='wallets'"));
    assertEquals(0, count("SELECT count(*) FROM organization_memberships WHERE user_id=?", id));
    assertEquals(0, count("SELECT count(*) FROM platform_user_roles WHERE user_id=?", id));
  }

  @Test
  void onboardingDerivesRestrictedScopesWithoutChangingScopeInsideTransaction() throws Exception {
    var created =
        successful(
            gql(
                aliceSession,
                "mutation{createOrganization(name:\"New access organization\"){organization{id} membership{role}}}",
                null));
    assertEquals("OWNER", created.at("/createOrganization/membership/role").asText());
    UUID createdId = UUID.fromString(created.at("/createOrganization/organization/id").asText());
    successful(gql(aliceSession, CURRENT, createdId));

    var bobScope = resolve(bob + "@access.example", b);
    var invitation =
        ExecutionContexts.call(
            bobScope,
            () ->
                organizations.invite(
                    b,
                    operator + "@access.example",
                    com.safostudio.payment.organization.domain.OrganizationRole.VIEWER));
    operatorSession = login(operator);
    var accepted =
        JSON.readTree(
            post(
                    operatorSession,
                    "/graphql",
                    Map.of(
                        "query",
                        "mutation($token:String!){acceptOrganizationInvitation(token:$token){membership{role}}}",
                        "variables",
                        Map.of("token", invitation.token())),
                    Map.of())
                .body());
    assertEquals(
        "VIEWER",
        successful(accepted).at("/acceptOrganizationInvitation/membership/role").asText());
    assertFalse(
        successful(gql(operatorSession, CURRENT, b))
            .at("/currentOrganization/permissions")
            .toString()
            .contains("platform:"));
  }

  private ExecutionContext resolve(String email, UUID org) {
    var principal = users.loadUserByUsername(email);
    var security = SecurityContextHolder.createEmptyContext();
    security.setAuthentication(
        UsernamePasswordAuthenticationToken.authenticated(
            principal, null, principal.getAuthorities()));
    SecurityContextHolder.setContext(security);
    return authorization.resolve(org, Environment.SANDBOX, false, UUID.randomUUID().toString());
  }

  @Test
  void workspaceGraphQlRequiresTenantScopeAndKeepsPlatformMetadataSeparate() throws Exception {
    successful(
        gql(
            aliceSession,
            "{organizationAccounts{id kind} organizationBalances{id amount asOf} organizationStatement(currency:\"USD\"){items{id kind amount} hasMore} organizationFeeAgreements(currency:\"USD\"){id fixedAmount percentage} organizationAudit{items{id action} hasMore} organizationNotifications{items{id message} hasMore}}",
            a));
    assertDenied(gql(aliceSession, "{organizationAccounts{id}}", null));
    assertDenied(
        gql(
            aliceSession,
            "{organizationBalances{id} organizationStatement(currency:\"USD\"){items{id}}}",
            null));
    assertDenied(gql(aliceSession, "{organizationAudit{items{id}}}", b));
    operatorSession = login(operator);
    assertDenied(gql(operatorSession, "{organizationAccounts{id}}", a));
    assertDenied(
        gql(operatorSession, "{platformProviderAccounts{id} organizationAudit{items{id}}}", null));
  }

  @Test
  void platformProviderApiResolvesConcreteServerEntityAndDoesNotAcceptTenantScope()
      throws Exception {
    operatorSession = login(operator);
    var platform =
        successful(gql(operatorSession, "{platformProviderAccounts{id region status}}", null));
    assertTrue(platform.path("platformProviderAccounts").isArray());
    assertDenied(gql(aliceSession, "{platformProviderAccounts{id}}", a));
    assertDenied(gql(operatorSession, "{providerConnections{id}}", a));
    assertDenied(gql(operatorSession, "{users{items{id}} platformProviderAccounts{id}}", null));
  }

  @Test
  void tenantConnectionRequestIsScopedAndMixedPlatformMutationHasNoSideEffects() throws Exception {
    String provider = "10000000-0000-0000-0000-000000000002";
    String mutation = "mutation{requestProviderConnection(providerId:\"" + provider + "\")}";
    assertDenied(gql(aliceSession, mutation, null));
    var requested = successful(gql(aliceSession, mutation, a));
    String id = requested.path("requestProviderConnection").asText();
    assertFalse(id.isBlank());
    assertEquals(
        id,
        successful(gql(aliceSession, "{providerConnectionRequests{id status}}", a))
            .path("providerConnectionRequests")
            .get(0)
            .path("id")
            .asText());
    assertTrue(
        successful(gql(bobSession, "{providerConnectionRequests{id}}", b))
            .path("providerConnectionRequests")
            .isEmpty());
    String mixed =
        "mutation{requestProviderConnection(providerId:\""
            + provider
            + "\") createPlatformProviderAccount(providerId:\""
            + provider
            + "\",region:\"LOCAL\")}";
    assertDenied(gql(aliceSession, mixed, a));
    assertEquals(
        1, count("SELECT count(*) FROM provider_connection_requests WHERE organization_id=?", a));
  }

  @Test
  void credentialMutationIsWriteOnlyAndOwnerCannotUseIt() throws Exception {
    operatorSession = login(operator);
    String root = "10000000-0000-0000-0000-000000000003";
    String name = "test_" + UUID.randomUUID().toString().replace("-", "");
    String secret = "never-echo-this-value-" + UUID.randomUUID();
    String mutation =
        "mutation{rotateProviderSecret(input:{accountId:\""
            + root
            + "\",name:\""
            + name
            + "\",value:\""
            + secret
            + "\",expectedVersion:-1})}";
    assertDenied(gql(aliceSession, mutation, a));
    var result = gql(operatorSession, mutation, null);
    assertTrue(successful(result).path("rotateProviderSecret").asBoolean());
    assertFalse(result.toString().contains(secret));
    var metadata =
        gql(
            operatorSession,
            "{providerSecretMetadata(accountId:\""
                + root
                + "\"){credentialKey keyVersion version revoked}}",
            null);
    successful(metadata);
    assertFalse(metadata.toString().contains(secret));
    assertDenied(
        gql(
            aliceSession,
            "{providerSecretMetadata(accountId:\"" + root + "\"){credentialKey}}",
            a));
  }

  private void changeViewer(String role, String status, String version) throws Exception {
    String mutation =
        """
        mutation($id:ID!,$version:String!,$role:OrganizationRole!,$status:MembershipStatus!){
          updateOrganizationMember(id:$id,version:$version,role:$role,status:$status){membership{id}}
        }
        """;
    successful(
        JSON.readTree(
            post(
                    bobSession,
                    "/graphql",
                    Map.of(
                        "query",
                        mutation,
                        "variables",
                        Map.of(
                            "id",
                            viewer.toString(),
                            "version",
                            version,
                            "role",
                            role,
                            "status",
                            status)),
                    Map.of("X-Organization-Id", b.toString()))
                .body()));
  }

  private String login(UUID id) throws Exception {
    var result =
        post(
            null,
            "/auth/login",
            Map.of("email", id + "@access.example", "password", PASSWORD),
            Map.of());
    assertEquals(200, result.statusCode(), result.body());
    return responseSession(result).orElseThrow();
  }

  private JsonNode gql(String session, String query, UUID org) throws Exception {
    var response =
        post(
            session,
            "/graphql",
            Map.of("query", query),
            org == null ? Map.of() : Map.of("X-Organization-Id", org.toString()));
    assertEquals(200, response.statusCode(), response.body());
    return JSON.readTree(response.body());
  }

  private HttpResponse<String> post(
      String session, String path, Object body, Map<String, String> headers) throws Exception {
    var csrf = loadCsrf(session);
    var protectedHeaders = new HashMap<>(headers);
    protectedHeaders.put("X-CSRF-TOKEN", csrf.token());
    return postRaw(csrf.session(), path, body, protectedHeaders);
  }

  private record BrowserCsrf(String session, String token) {}

  private BrowserCsrf loadCsrf(String session) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/auth/csrf"))
            .timeout(Duration.ofSeconds(20))
            .GET();
    if (session != null) request.header("Cookie", session);
    var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    assertTrue(response.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
    var csrf = JSON.readTree(response.body());
    assertEquals("X-CSRF-TOKEN", csrf.path("headerName").asText());
    return new BrowserCsrf(responseSession(response).orElse(session), csrf.path("token").asText());
  }

  private static Optional<String> responseSession(HttpResponse<?> response) {
    return response.headers().allValues("Set-Cookie").stream()
        .filter(cookie -> cookie.startsWith("JSESSIONID="))
        .map(cookie -> cookie.split(";", 2)[0])
        .findFirst();
  }

  private HttpResponse<String> postRaw(
      String session, String path, Object body, Map<String, String> headers) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    if (session != null) request.header("Cookie", session);
    headers.forEach(request::header);
    return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static JsonNode successful(JsonNode response) {
    assertFalse(response.has("errors"), response.toString());
    assertNotNull(response.get("data"), response.toString());
    return response.get("data");
  }

  private static void assertDenied(JsonNode response) {
    assertTrue(response.path("errors").isArray(), response.toString());
    assertFalse(response.path("errors").isEmpty(), response.toString());
    assertEquals(
        "FORBIDDEN", response.path("errors").get(0).at("/extensions/classification").asText());
  }

  private Connection owner() throws Exception {
    return DriverManager.getConnection(DATABASE, ownerUser, ownerPassword);
  }

  private static void sql(Connection connection, String sql, Object... args) throws Exception {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      statement.executeUpdate();
    }
  }

  private void ownerUpdate(String sql, Object... args) throws Exception {
    try (var connection = owner()) {
      sql(connection, sql, args);
    }
  }

  private long count(String sql, Object... args) throws Exception {
    try (var connection = owner();
        var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next());
        return rows.getLong(1);
      }
    }
  }
}
