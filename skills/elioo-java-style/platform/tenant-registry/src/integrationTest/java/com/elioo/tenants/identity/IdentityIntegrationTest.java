package com.elioo.tenants.identity;

import static com.elioo.tenants.tenant.TenantFixtures.slug;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.config.RegistryProperties.Audit;
import com.elioo.tenants.config.RegistryProperties.Context;
import com.elioo.tenants.config.RegistryProperties.Database;
import com.elioo.tenants.config.RegistryProperties.Flags;
import com.elioo.tenants.config.RegistryProperties.Keycloak;
import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.core.validation.ErrorCode;
import com.elioo.tenants.lifecycle.LifecycleStep;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.Processes;
import com.elioo.tenants.lifecycle.StepFailedException;
import com.elioo.tenants.lifecycle.StepResult;
import com.elioo.tenants.lifecycle.StepRun;
import com.elioo.tenants.lifecycle.StepStore;
import com.elioo.tenants.support.DownPort;
import com.elioo.tenants.support.KeycloakContainer;
import com.elioo.tenants.support.KeycloakProbe;
import com.elioo.tenants.support.RegistryDatabase;
import com.elioo.tenants.tenant.NewTenantRequest;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantHistory;
import com.elioo.tenants.tenant.TenantStore;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * The identity steps and the credential hand-over against a real Keycloak and the registry's Postgres, called directly.
 * The tenants are made once, in order, and the tests read what the steps made; the deletes run last.
 */
@DisplayName("Identity steps")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class IdentityIntegrationTest {

    private static final String GATEWAY_SECRET = "gw-secret-0123456789abcdef";
    private static final String AUDIT_SECRET = "audit-secret-0123456789abcdef";
    private static final String GATEWAY = "health-gateway";
    private static final String SHARED = "shared";
    private static final String PASSWORD = "Passw0rd-for-the-test-1!";
    private static final Path OVERLAY_ENV = Path.of("src/integrationTest/resources/overlay-test.env");

    private static RegistryProperties settings;
    private static KeycloakAdmin admin;
    private static OverlayRunner overlay;
    private static TenantStore tenants;
    private static StepStore steps;
    private static TenantHistory history;
    private static JdbcClient jdbc;
    private static IdentityStep identity;
    private static SeedAdminStep seedAdmin;
    private static DeleteIdentityStep deleteIdentity;
    private static Credentials credentials;
    private static ListAppender<ILoggingEvent> logs;

    private static String acme;
    private static String beta;
    private static String gamma;
    private static String delta;
    private static int firstOverlayChanges;

    private static Keycloak keycloak(String adminPassword) {
        return keycloak(KeycloakContainer.url(), adminPassword, GATEWAY_SECRET);
    }

    private static Keycloak keycloak(String url, String adminPassword, String gatewaySecret) {
        return new Keycloak(url, "master", KeycloakContainer.ADMIN_USER, adminPassword, SHARED, "t-",
                "tenants.internal", OVERLAY_ENV.toString(), "overlay", KeycloakContainer.kcadm(), gatewaySecret, AUDIT_SECRET,
                "admin", List.of("doctor"), "https://{host}");
    }

    private static RegistryProperties properties(Keycloak keycloak) {
        return new RegistryProperties(Map.of("main", new Database("jdbc:postgresql://db/main", "tenant_provisioner", "pw")),
                Map.of("clinic", new Context("main", List.of("appointment"))), "example.org", keycloak,
                new Flags("http://flags:8080", "token", Map.of()), new Audit(false), 50, Duration.ofMinutes(15),
                Duration.ofHours(6), Duration.ofSeconds(5));
    }

    private static Tenant insert(String id, List<String> modes, List<String> hosts, Tenant.FirstAdmin firstAdmin,
            Tenant.ApiClient apiClient) {
        Tenant tenant = new NewTenantRequest(id, "Tenant " + id, modes, hosts, null, null, null, null, firstAdmin, apiClient)
                .toTenant(settings, Clock.systemUTC());
        tenants.insert(tenant);
        steps.start(id, Process.PROVISION, Processes.PROVISION);
        return tenants.get(id);
    }

    /** Runs a step as the engine does: begin, run, finish. */
    private static StepResult runStep(LifecycleStep step, String id) {
        StepRun run = steps.begin(id, step.process(), step.name(), Instant.now());
        StepResult result = step.run(tenants.get(id), run);
        steps.finish(id, step.process(), step.name(), result, Instant.now());
        return result;
    }

    private static JsonNode detail(StepResult result) {
        return ((StepResult.Done) result).detail();
    }

    private static StepRun stub(String name) {
        return new StepRun(Process.PROVISION, name, 2, Instant.now(), null);
    }

    private static String realmOf(String id) {
        return "t-" + id;
    }

    @BeforeAll
    static void provision() {
        settings = properties(keycloak(KeycloakContainer.ADMIN_PASSWORD));
        DataSource dataSource = new DriverManagerDataSource(RegistryDatabase.POSTGRES.getJdbcUrl(), RegistryDatabase.RUNTIME,
                RegistryDatabase.RUNTIME_PASSWORD);
        jdbc = JdbcClient.create(dataSource);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        JsonMapper mapper = JsonMapper.builder().build();
        tenants = new TenantStore(jdbc, tx, mapper, Clock.systemUTC());
        steps = new StepStore(jdbc, tx, mapper);
        history = new TenantHistory(jdbc, mapper, Clock.systemUTC());
        admin = new KeycloakAdmin(settings.keycloak(), Clock.systemUTC());
        overlay = new OverlayRunner(settings.keycloak(), Duration.ofMinutes(10));
        identity = new IdentityStep(overlay, admin, tenants, settings);
        seedAdmin = new SeedAdminStep(admin, settings);
        deleteIdentity = new DeleteIdentityStep(admin, settings);
        credentials = new Credentials(tenants, steps, history, admin, settings);

        // After the database: its migrate run reconfigures logging and would drop the appender.
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        logs = new ListAppender<>();
        logs.start();
        root.addAppender(logs);

        // The shared realm: made through the admin API, then the overlay in shared-realm mode.
        KeycloakProbe.createRealm(SHARED);
        overlay.run(new OverlayRequest(SHARED, "shared-realm", null, false, null, null, null, null, List.of()));

        acme = slug();
        insert(acme, List.of("realm", "api-client"), List.of("care.example.org"), new Tenant.FirstAdmin("admin", "admin@acme.example.org"),
                new Tenant.ApiClient("client-secret", null));
        StepResult first = runStep(identity, acme);
        firstOverlayChanges = detail(first).get("overlayChanges").asInt();
        runStep(seedAdmin, acme);

        beta = slug();
        gamma = slug();
        for (String id : List.of(beta, gamma)) {
            insert(id, List.of("organization"), List.of(), new Tenant.FirstAdmin("owner", "owner@example.org"), null);
            runStep(identity, id);
            runStep(seedAdmin, id);
        }

        delta = slug();
        insert(delta, List.of("api-client"), List.of(), null, new Tenant.ApiClient("client-secret", null));
        runStep(identity, delta);
        runStep(seedAdmin, delta);
    }

    @AfterAll
    static void detach() {
        ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
    }

    private static void enableDirectGrants(String realm) {
        KeycloakProbe.updateClient(realm, GATEWAY, client -> client.put("directAccessGrantsEnabled", true));
    }

    private static String loginToken(String realm, String username, String scope) {
        KeycloakProbe.Reply reply = KeycloakProbe.passwordGrant(realm, GATEWAY, KeycloakProbe.clientSecret(realm, GATEWAY),
                username, PASSWORD, scope);
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);
        return reply.body().get("access_token").asString();
    }

    private static final java.util.Set<String> SIGN_IN_READY = new java.util.HashSet<>();

    /** Gives a user a password once: the realm's policy refuses the same one again. */
    private static void readyToSignIn(String realm, String username) {
        if (SIGN_IN_READY.add(realm + "/" + username)) {
            KeycloakProbe.makeLoginReady(realm, username, PASSWORD);
        }
    }

    private static void firstAdminCanSignIn(String realm, String id, String username) {
        String userId = steps.of(id).stream().filter(row -> row.step().equals("seed-admin")).findFirst()
                .orElseThrow().detail().get("userId").asString();
        admin.resetTemporaryPassword(realm, userId);
        readyToSignIn(realm, username);
    }

    @Test
    @Order(1)
    @DisplayName("realmModeCreatesTheRealmAndTokensCarryTenantClaims")
    void realmModeCreatesTheRealmAndTokensCarryTenantClaims() {
        String realm = realmOf(acme);
        assertThat(admin.realmExists(realm)).isTrue();
        assertThat(tenants.get(acme).identity().realm()).isEqualTo(realm);
        assertThat(tenants.get(acme).identity().clientIds()).containsExactly("api-" + acme);

        KeycloakProbe.Reply credentialsGrant = KeycloakProbe.clientCredentials(realm, "api-" + acme,
                KeycloakProbe.clientSecret(realm, "api-" + acme));
        assertThat(credentialsGrant.status()).isEqualTo(200);
        JsonNode apiClaims = KeycloakProbe.claims(credentialsGrant.body().get("access_token").asString());
        assertThat(apiClaims.get("tenant_id").asString()).isEqualTo(acme);
        assertThat(apiClaims.get("tenant_mode").asString()).isEqualTo("api-client");

        enableDirectGrants(realm);
        firstAdminCanSignIn(realm, acme, "admin");
        JsonNode claims = KeycloakProbe.claims(loginToken(realm, "admin", "openid"));
        assertThat(claims.get("tenant_id").asString()).isEqualTo(acme);
        assertThat(claims.get("tenant_mode").asString()).isEqualTo("realm");
        List<String> roles = new ArrayList<>();
        claims.get("realm_access").get("roles").forEach(role -> roles.add(role.asString()));
        assertThat(roles).contains("admin");
    }

    @Test
    @Order(2)
    @DisplayName("gatewayClientSecretIsTheSharedOne")
    void gatewayClientSecretIsTheSharedOne() {
        String realm = realmOf(acme);
        KeycloakProbe.updateClient(realm, GATEWAY, client -> client.put("serviceAccountsEnabled", true));
        assertThat(KeycloakProbe.clientCredentials(realm, GATEWAY, GATEWAY_SECRET).status()).isEqualTo(200);
        assertThat(KeycloakProbe.clientCredentials(realm, GATEWAY, "not-the-secret").status()).isEqualTo(401);
        KeycloakProbe.updateClient(realm, "health-audit", client -> client.put("serviceAccountsEnabled", true));
        assertThat(KeycloakProbe.clientCredentials(realm, "health-audit", AUDIT_SECRET).status()).isEqualTo(200);
    }

    @Test
    @Order(3)
    @DisplayName("gatewayClientHasRedirectAndLogoutUriPerHost")
    void gatewayClientHasRedirectAndLogoutUriPerHost() {
        JsonNode client = KeycloakProbe.client(realmOf(acme), GATEWAY);
        List<String> redirects = new ArrayList<>();
        client.get("redirectUris").forEach(uri -> redirects.add(uri.asString()));
        assertThat(redirects).contains("https://" + acme + ".example.org/login/oauth2/code/tenant-" + acme,
                "https://care.example.org/login/oauth2/code/tenant-" + acme);
        String logout = client.get("attributes").get("post.logout.redirect.uris").asString();
        assertThat(logout.split("##")).contains("https://" + acme + ".example.org/", "https://care.example.org/");
    }

    @Test
    @Order(3)
    @DisplayName("auditConsoleClientHasTheTenantRedirect")
    void auditConsoleClientHasTheTenantRedirect() {
        // The audit console signs the tenant's auditors in through its registration tenant-<slug>.
        JsonNode client = KeycloakProbe.client(realmOf(acme), "health-audit");
        List<String> redirects = new ArrayList<>();
        client.get("redirectUris").forEach(uri -> redirects.add(uri.asString()));
        assertThat(redirects).containsExactly("https://audit.example.org/login/oauth2/code/tenant-" + acme);
    }

    @Test
    @Order(4)
    @DisplayName("introspectionCarriesTenantClaims")
    void introspectionCarriesTenantClaims() {
        String realm = realmOf(acme);
        String token = loginToken(realm, "admin", "openid");
        KeycloakProbe.Reply answer = KeycloakProbe.introspect(realm, GATEWAY, GATEWAY_SECRET, token);
        assertThat(answer.body().get("active").asBoolean()).isTrue();
        assertThat(answer.body().get("tenant_id").asString()).isEqualTo(acme);
        assertThat(answer.body().get("tenant_mode").asString()).isEqualTo("realm");

        enableDirectGrants(SHARED);
        readyToSignIn(SHARED, "owner");
        String orgToken = loginToken(SHARED, "owner", "openid organization:" + beta);
        KeycloakProbe.Reply orgAnswer = KeycloakProbe.introspect(SHARED, GATEWAY, KeycloakProbe.clientSecret(SHARED, GATEWAY), orgToken);
        assertThat(orgAnswer.body().get("tenant_id").asString()).isEqualTo(beta);
        assertThat(orgAnswer.body().get("tenant_mode").asString()).isEqualTo("organization");
        assertThat(orgAnswer.body().get("organization").get(beta).get("id").asString())
                .isEqualTo(tenants.get(beta).identity().organizationId());
    }

    @Test
    @Order(5)
    @DisplayName("apiClientHasClientCredentialsOnly")
    void apiClientHasClientCredentialsOnly() {
        JsonNode client = KeycloakProbe.client(realmOf(acme), "api-" + acme);
        assertThat(client.get("serviceAccountsEnabled").asBoolean()).isTrue();
        assertThat(client.get("standardFlowEnabled").asBoolean()).isFalse();
        assertThat(client.get("implicitFlowEnabled").asBoolean()).isFalse();
        assertThat(client.get("directAccessGrantsEnabled").asBoolean()).isFalse();
        // An API-client-only tenant has its client in the shared realm.
        assertThat(tenants.get(delta).identity().realm()).isNull();
        assertThat(tenants.get(delta).identity().clientIds()).containsExactly("api-" + delta);
        assertThat(KeycloakProbe.client(SHARED, "api-" + delta).get("serviceAccountsEnabled").asBoolean()).isTrue();
    }

    @Test
    @Order(6)
    @DisplayName("organizationModeTokenCarriesTheActiveOrganization")
    void organizationModeTokenCarriesTheActiveOrganization() {
        String betaOrg = tenants.get(beta).identity().organizationId();
        String gammaOrg = tenants.get(gamma).identity().organizationId();
        assertThat(betaOrg).isNotBlank().isNotEqualTo(gammaOrg);
        String ownerId = KeycloakProbe.user(SHARED, "owner").get("id").asString();
        assertThat(admin.organizationsOf(SHARED, ownerId)).isEqualTo(2);
        assertThat(admin.organizationMembers(SHARED, betaOrg)).containsExactly(ownerId);

        readyToSignIn(SHARED, "owner");
        JsonNode betaClaims = KeycloakProbe.claims(loginToken(SHARED, "owner", "openid organization:" + beta));
        JsonNode gammaClaims = KeycloakProbe.claims(loginToken(SHARED, "owner", "openid organization:" + gamma));
        assertThat(betaClaims.get("tenant_id").asString()).isEqualTo(beta);
        assertThat(betaClaims.get("tenant_mode").asString()).isEqualTo("organization");
        assertThat(gammaClaims.get("tenant_id").asString()).isEqualTo(gamma);
    }

    @Test
    @Order(0)
    @DisplayName("identityStepIsIdempotentAfterACrash")
    void identityStepIsIdempotentAfterACrash() {
        // The first run created everything and the "crash" lost its row: the same step runs again.
        assertThat(firstOverlayChanges).isPositive();
        StepResult again = identity.run(tenants.get(acme), stub("identity"));
        assertThat(detail(again).get("overlayChanges").asInt()).isZero();
        assertThat(tenants.get(acme).identity().realm()).isEqualTo(realmOf(acme));
        StepResult againOrganization = identity.run(tenants.get(beta), stub("identity"));
        assertThat(detail(againOrganization).get("organizationId").asString()).isEqualTo(tenants.get(beta).identity().organizationId());
        // The seed admin runs again too: the same user.
        StepResult seeded = seedAdmin.run(tenants.get(acme), stub("seed-admin"));
        assertThat(detail(seeded).get("userId").asString()).isEqualTo(KeycloakProbe.user(realmOf(acme), "admin").get("id").asString());
        // An organization's first admin is a member already: adding again is done.
        StepResult seededAgain = seedAdmin.run(tenants.get(beta), stub("seed-admin"));
        assertThat(admin.organizationMembers(SHARED, tenants.get(beta).identity().organizationId()))
                .containsExactly(detail(seededAgain).get("userId").asString());
    }

    @Test
    @Order(8)
    @DisplayName("issuingTheCredentialRotatesTheSecret")
    void issuingTheCredentialRotatesTheSecret() {
        String realm = realmOf(acme);
        String old = KeycloakProbe.clientSecret(realm, "api-" + acme);
        String fresh = credentials.issueApiClientSecret(acme, "tester");
        assertThat(fresh).isNotBlank().isNotEqualTo(old);
        assertThat(KeycloakProbe.clientCredentials(realm, "api-" + acme, old).status()).isEqualTo(401);
        assertThat(KeycloakProbe.clientCredentials(realm, "api-" + acme, fresh).status()).isEqualTo(200);

        assertThat(history.of(acme)).anySatisfy(row -> {
            assertThat(row.action()).isEqualTo("CREDENTIAL_ISSUED");
            assertThat(row.actor()).isEqualTo("tester");
        });
        assertThat(everythingTheRegistryKeeps()).doesNotContain(fresh, old);
        assertThat(everythingLogged()).doesNotContain(fresh, old);

        // An API-client-only tenant has its client in the shared realm.
        String deltaSecret = credentials.issueApiClientSecret(delta, "tester");
        assertThat(KeycloakProbe.clientCredentials(SHARED, "api-" + delta, deltaSecret).status()).isEqualTo(200);
    }

    @Test
    @Order(9)
    @DisplayName("resetFirstAdminPasswordIsTemporary")
    void resetFirstAdminPasswordIsTemporary() {
        String realm = realmOf(acme);
        String temporary = credentials.resetFirstAdminPassword(acme, "tester");
        assertThat(temporary).hasSize(24);
        assertThat(credentials.firstAdminUsername(acme)).isEqualTo("admin");
        JsonNode user = KeycloakProbe.user(realm, "admin");
        List<String> actions = new ArrayList<>();
        user.get("requiredActions").forEach(action -> actions.add(action.asString()));
        assertThat(actions).contains("UPDATE_PASSWORD");
        assertThat(history.of(acme)).anySatisfy(row -> assertThat(row.action()).isEqualTo("FIRST_ADMIN_PASSWORD_RESET"));
        assertThat(everythingTheRegistryKeeps()).doesNotContain(temporary);
        assertThat(everythingLogged()).doesNotContain(temporary);
    }

    @Test
    @Order(10)
    @DisplayName("credentialsRefuseWhatDoesNotApply")
    void credentialsRefuseWhatDoesNotApply() {
        // An organization tenant has no API client; an API-client-only tenant has no first admin.
        assertThatThrownBy(() -> credentials.issueApiClientSecret(beta, "tester")).isInstanceOfSatisfying(AppException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CONFLICT));
        assertThatThrownBy(() -> credentials.resetFirstAdminPassword(delta, "tester")).isInstanceOfSatisfying(AppException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CONFLICT));
        // A tenant whose seed-admin has not run.
        String fresh = slug();
        insert(fresh, List.of("realm"), List.of(), new Tenant.FirstAdmin("admin", "admin@fresh.example.org"), null);
        assertThatThrownBy(() -> credentials.resetFirstAdminPassword(fresh, "tester")).isInstanceOfSatisfying(AppException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CONFLICT));
        assertThatThrownBy(() -> credentials.resetFirstAdminPassword("nobody-here", "tester")).isInstanceOfSatisfying(AppException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    @Test
    @Order(11)
    @DisplayName("aChangeOfHostsReRunsTheOverlayWithTheNewOrigins")
    void aChangeOfHostsReRunsTheOverlayWithTheNewOrigins() {
        Tenant current = tenants.get(acme);
        List<String> hosts = new ArrayList<>(current.hosts());
        hosts.remove("care.example.org");
        hosts.add("new.example.org");
        Tenant changed = tenants.update(acme, tenant -> tenant.withSettings(tenant.name(), tenant.plan(), tenant.limits(),
                tenant.offboarding(), hosts));
        // An entry an operator added by hand, not built from the gateway origin: the sync leaves it.
        KeycloakProbe.updateClient(realmOf(acme), GATEWAY, client -> ((ArrayNode) client.get("redirectUris"))
                .add("https://manual.example.net/callback"));
        String removedRedirect = "https://care.example.org/login/oauth2/code/tenant-" + acme;

        new RealmHostsSync(overlay, admin, history, settings).run(changed);

        JsonNode client = KeycloakProbe.client(realmOf(acme), GATEWAY);
        List<String> redirects = new ArrayList<>();
        client.get("redirectUris").forEach(uri -> redirects.add(uri.asString()));
        assertThat(redirects).contains("https://new.example.org/login/oauth2/code/tenant-" + acme,
                "https://" + acme + ".example.org/login/oauth2/code/tenant-" + acme, "https://manual.example.net/callback")
                // The removed host is no redirect URI of the realm any more.
                .doesNotContain(removedRedirect);
        assertThat(client.get("attributes").get("post.logout.redirect.uris").asString().split("##"))
                .contains("https://new.example.org/", "https://" + acme + ".example.org/")
                .doesNotContain("https://care.example.org/");
        List<String> origins = new ArrayList<>();
        client.get("webOrigins").forEach(origin -> origins.add(origin.asString()));
        assertThat(origins).contains("https://new.example.org", "https://" + acme + ".example.org")
                .doesNotContain("https://care.example.org");
        assertThat(history.of(acme)).filteredOn(row -> row.action().equals("hosts-synced")).last()
                .satisfies(row -> assertThat(row.detail().get("removed").toString()).contains("redirectUris " + removedRedirect,
                        "post.logout.redirect.uris https://care.example.org/", "webOrigins https://care.example.org"));
    }

    @Test
    @Order(12)
    @DisplayName("overlayFailureFailsTheStepWithoutSecrets")
    void overlayFailureFailsTheStepWithoutSecrets() {
        String wrong = "wrong-admin-password-xyz";
        RegistryProperties wrongSettings = properties(keycloak(wrong));
        IdentityStep failing = new IdentityStep(new OverlayRunner(wrongSettings.keycloak(), Duration.ofMinutes(2)), admin, tenants,
                wrongSettings);
        String id = slug();
        insert(id, List.of("realm"), List.of(), new Tenant.FirstAdmin("admin", "admin@x.example.org"), null);

        assertThatThrownBy(() -> failing.run(tenants.get(id), stub("identity")))
                .isInstanceOf(StepFailedException.class)
                .hasMessageStartingWith("overlay exited 1: FAIL overlay: cannot sign in")
                .hasMessageNotContaining(wrong);
        assertThat(everythingLogged()).doesNotContain(wrong);
        assertThat(everythingTheRegistryKeeps()).doesNotContain(wrong);
        // The rendered env file is gone after a failed run too.
        assertThat(new File(System.getProperty("java.io.tmpdir")).list((dir, name) -> name.startsWith("registry-overlay-"))).isEmpty();
    }

    @Test
    @Order(13)
    @DisplayName("aFirstAdminNeverTakesOverAnotherTenantsUserWithTheSameUsername")
    void aFirstAdminNeverTakesOverAnotherTenantsUserWithTheSameUsername() {
        // gamma's first admin is owner/owner@example.org. Epsilon's is owner/boss@epsilon.example.org: another person.
        String epsilon = slug();
        insert(epsilon, List.of("organization"), List.of(), new Tenant.FirstAdmin("owner", "boss@epsilon.example.org"), null);
        runStep(identity, epsilon);
        String epsilonOrg = tenants.get(epsilon).identity().organizationId();
        String ownerId = KeycloakProbe.user(SHARED, "owner").get("id").asString();
        int organizationsBefore = admin.organizationsOf(SHARED, ownerId);

        assertThatThrownBy(() -> seedAdmin.run(tenants.get(epsilon), stub("seed-admin")))
                .isInstanceOf(StepFailedException.class)
                .hasMessage("seed-admin: username owner belongs to another user in the shared realm");
        assertThat(admin.organizationMembers(SHARED, epsilonOrg)).isEmpty();
        assertThat(admin.organizationsOf(SHARED, ownerId)).isEqualTo(organizationsBefore);
        // The same person with the email written in other letters is the same person.
        String sameEmail = slug();
        insert(sameEmail, List.of("organization"), List.of(), new Tenant.FirstAdmin("owner", "OWNER@Example.org"), null);
        runStep(identity, sameEmail);
        assertThat(detail(runStep(seedAdmin, sameEmail)).get("userId").asString()).isEqualTo(ownerId);
        // The same person under another username is the same user too: matched by email, a member of this organization as
        // well, and the password answer names the username the person signs in with.
        String otherName = slug();
        insert(otherName, List.of("organization"), List.of(), new Tenant.FirstAdmin("owner-two", "owner@example.org"), null);
        runStep(identity, otherName);
        assertThat(detail(runStep(seedAdmin, otherName)).get("userId").asString()).isEqualTo(ownerId);
        assertThat(admin.organizationMembers(SHARED, tenants.get(otherName).identity().organizationId())).containsExactly(ownerId);
        assertThat(KeycloakProbe.user(SHARED, "owner-two")).isNull();
        assertThat(credentials.firstAdminUsername(otherName)).isEqualTo("owner");
        deleteIdentity.run(tenants.get(otherName), stub("delete-identity"));
        deleteIdentity.run(tenants.get(sameEmail), stub("delete-identity"));
        deleteIdentity.run(tenants.get(epsilon), stub("delete-identity"));
    }

    @Test
    @Order(14)
    @DisplayName("resetFirstAdminPasswordIsRefusedForAPersonInAnotherTenantsOrganization")
    void resetFirstAdminPasswordIsRefusedForAPersonInAnotherTenantsOrganization() {
        // owner is the first admin of beta and gamma: neither may hand out a password for them.
        assertThatThrownBy(() -> credentials.resetFirstAdminPassword(gamma, "tester")).isInstanceOfSatisfying(AppException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CONFLICT));
        assertThat(history.of(gamma)).extracting(TenantHistory.HistoryRow::action).doesNotContain("FIRST_ADMIN_PASSWORD_RESET");
    }

    @Test
    @Order(15)
    @DisplayName("anUnreachableKeycloakIsADownstreamFailureWithoutDetails")
    void anUnreachableKeycloakIsADownstreamFailureWithoutDetails() {
        RegistryProperties down = properties(keycloak(DownPort.url(), KeycloakContainer.ADMIN_PASSWORD, GATEWAY_SECRET));
        Credentials unreachable = new Credentials(tenants, steps, history, new KeycloakAdmin(down.keycloak(), Clock.systemUTC()), down);

        assertThatThrownBy(() -> unreachable.issueApiClientSecret(acme, "tester")).isInstanceOfSatisfying(AppException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE);
            assertThat(e).hasMessageContaining("could not be reached").hasMessageNotContaining(KeycloakContainer.ADMIN_PASSWORD);
        });
        assertThatThrownBy(() -> unreachable.resetFirstAdminPassword(acme, "tester")).isInstanceOfSatisfying(AppException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE));
    }

    @Test
    @Order(16)
    @DisplayName("deleteIdentityFindsWhatAFailedIdentityStepLeftBehind")
    void deleteIdentityFindsWhatAFailedIdentityStepLeftBehind() {
        // No gateway secret is configured, so the realm is made and then the step fails before it writes the record.
        RegistryProperties noSecret = properties(keycloak(KeycloakContainer.url(), KeycloakContainer.ADMIN_PASSWORD, ""));
        IdentityStep failing = new IdentityStep(new OverlayRunner(noSecret.keycloak(), Duration.ofMinutes(5)), admin, tenants, noSecret);
        String half = slug();
        insert(half, List.of("realm"), List.of("half.example.org"), new Tenant.FirstAdmin("admin", "admin@half.example.org"), null);
        assertThatThrownBy(() -> failing.run(tenants.get(half), stub("identity"))).isInstanceOf(StepFailedException.class)
                .hasMessage("the gateway client secret is not configured");
        assertThat(tenants.get(half).identity().realm()).isNull();
        assertThat(admin.realmExists(realmOf(half))).isTrue();

        deleteIdentity.run(tenants.get(half), stub("delete-identity"));
        assertThat(admin.realmExists(realmOf(half))).isFalse();

        // An organization and an API client made before the record was written.
        String orphan = slug();
        insert(orphan, List.of("organization", "api-client"), List.of(), new Tenant.FirstAdmin("admin", "admin@orphan.example.org"),
                new Tenant.ApiClient("client-secret", null));
        String orgId = admin.ensureOrganization(SHARED, orphan, "Tenant " + orphan, orphan + ".tenants.internal");
        overlay.run(new OverlayRequest(SHARED, "shared-realm", orphan, false, orphan, List.of("doctor"), "client-secret", null, List.of()));
        assertThat(KeycloakProbe.adminGet("/" + SHARED + "/clients?clientId=api-" + orphan)).isNotEmpty();
        assertThat(tenants.get(orphan).identity().organizationId()).isNull();

        deleteIdentity.run(tenants.get(orphan), stub("delete-identity"));
        assertThat(KeycloakProbe.admin("GET", "/" + SHARED + "/organizations/" + orgId, null).status()).isEqualTo(404);
        assertThat(KeycloakProbe.adminGet("/" + SHARED + "/clients?clientId=api-" + orphan)).isEmpty();
    }

    /** A user made by hand in the shared realm, as a person or another tool would, with the realm roles named. */
    private static String userMadeElsewhere(String username, String email, String... realmRoles) {
        tools.jackson.databind.node.ObjectNode body = KeycloakProbe.array().objectNode().put("username", username)
                .put("email", email).put("enabled", true);
        assertThat(KeycloakProbe.admin("POST", "/" + SHARED + "/users", body).status()).isEqualTo(201);
        String id = KeycloakProbe.user(SHARED, username).get("id").asString();
        for (String role : realmRoles) {
            int made = KeycloakProbe.admin("POST", "/" + SHARED + "/roles", KeycloakProbe.array().objectNode().put("name", role)).status();
            assertThat(made).isIn(201, 409);
            tools.jackson.databind.node.ArrayNode mapping = KeycloakProbe.array();
            mapping.add(KeycloakProbe.adminGet("/" + SHARED + "/roles/" + role));
            assertThat(KeycloakProbe.admin("POST", "/" + SHARED + "/users/" + id + "/role-mappings/realm", mapping).status())
                    .isEqualTo(204);
        }
        return id;
    }

    private static List<String> realmRolesOf(String userId) {
        List<String> names = new ArrayList<>();
        KeycloakProbe.adminGet("/" + SHARED + "/users/" + userId + "/role-mappings/realm").forEach(role -> names.add(role.get("name").asString()));
        return names;
    }

    @Test
    @Order(17)
    @DisplayName("aPlatformStaffAccountIsNeverAttachedAsAFirstAdmin")
    void aPlatformStaffAccountIsNeverAttachedAsAFirstAdmin() {
        String staffAdmin = userMadeElsewhere("staff-admin", "staff-admin@platform.example.org", "platform-admin");
        String staffAuditor = userMadeElsewhere("staff-auditor", "staff-auditor@platform.example.org", "platform-auditor");
        for (String[] staff : new String[][] {{"staff-admin", staffAdmin, "platform-admin"},
            {"staff-auditor", staffAuditor, "platform-auditor"}}) {
            String id = slug();
            insert(id, List.of("organization"), List.of(), new Tenant.FirstAdmin(staff[0], staff[0] + "@platform.example.org"), null);
            runStep(identity, id);
            String organization = tenants.get(id).identity().organizationId();

            assertThatThrownBy(() -> seedAdmin.run(tenants.get(id), stub("seed-admin")))
                    .isInstanceOf(StepFailedException.class)
                    .hasMessage("seed-admin: user " + staff[0] + " holds the realm role " + staff[2]
                            + "; a platform account is never a tenant's first admin");
            assertThat(admin.organizationMembers(SHARED, organization)).isEmpty();
            assertThat(realmRolesOf(staff[1])).doesNotContain("admin");
            deleteIdentity.run(tenants.get(id), stub("delete-identity"));
            assertThat(KeycloakProbe.user(SHARED, staff[0])).isNotNull();
        }
    }

    @Test
    @Order(18)
    @DisplayName("aUserTheRegistryDidNotCreateIsNeitherResetNorDeleted")
    void aUserTheRegistryDidNotCreateIsNeitherResetNorDeleted() {
        String outsider = userMadeElsewhere("outsider", "outsider@example.org");
        String id = slug();
        insert(id, List.of("organization"), List.of(), new Tenant.FirstAdmin("outsider", "outsider@example.org"), null);
        runStep(identity, id);
        assertThat(detail(runStep(seedAdmin, id)).get("userId").asString()).isEqualTo(outsider);
        assertThat(admin.organizationMembers(SHARED, tenants.get(id).identity().organizationId())).containsExactly(outsider);

        assertThatThrownBy(() -> credentials.resetFirstAdminPassword(id, "tester")).isInstanceOfSatisfying(AppException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CONFLICT);
            assertThat(e.getDetails()).contains("was not created by the registry");
        });
        assertThat(history.of(id)).extracting(TenantHistory.HistoryRow::action).doesNotContain("FIRST_ADMIN_PASSWORD_RESET");

        JsonNode result = detail(deleteIdentity.run(tenants.get(id), stub("delete-identity")));
        assertThat(KeycloakProbe.user(SHARED, "outsider")).isNotNull();
        assertThat(result.get("usersDeleted").asInt()).isZero();
        assertThat(result.get("usersKept").asInt()).isEqualTo(1);
        // A first admin the registry made carries the mark, and only it is deleted.
        assertThat(KeycloakProbe.adminGet("/" + SHARED + "/users/" + outsider).path("attributes").has(KeycloakAdmin.CREATED_BY))
                .isFalse();
        String ownerId = KeycloakProbe.user(SHARED, "owner").get("id").asString();
        assertThat(KeycloakProbe.adminGet("/" + SHARED + "/users/" + ownerId).path("attributes").path(KeycloakAdmin.CREATED_BY)
                .path(0).asString()).isEqualTo(KeycloakAdmin.CREATED);
    }

    @Test
    @Order(20)
    @DisplayName("logsAndRecordsNeverHoldAnAdminPasswordOrAClientSecret")
    void logsAndRecordsNeverHoldAnAdminPasswordOrAClientSecret() {
        String logged = everythingLogged();
        assertThat(logged).contains("overlay: ");
        assertThat(logged).doesNotContain(KeycloakContainer.ADMIN_PASSWORD, GATEWAY_SECRET, AUDIT_SECRET);
        assertThat(everythingTheRegistryKeeps()).doesNotContain(KeycloakContainer.ADMIN_PASSWORD, GATEWAY_SECRET, AUDIT_SECRET);
    }

    @Test
    @Order(30)
    @DisplayName("deleteIdentityRemovesRealmOrganizationClientAndOrphanUsers")
    void deleteIdentityRemovesRealmOrganizationClientAndOrphanUsers() {
        String betaOrg = tenants.get(beta).identity().organizationId();
        String onlyBeta = admin.ensureUser(SHARED, "betaonly", "betaonly@example.org", "patient");
        admin.addMember(SHARED, betaOrg, onlyBeta);
        String ownerId = KeycloakProbe.user(SHARED, "owner").get("id").asString();

        deleteIdentity.run(tenants.get(beta), stub("delete-identity"));
        assertThat(KeycloakProbe.admin("GET", "/" + SHARED + "/organizations/" + betaOrg, null).status()).isEqualTo(404);
        assertThat(KeycloakProbe.user(SHARED, "betaonly")).isNull();
        assertThat(KeycloakProbe.user(SHARED, "owner")).isNotNull();
        assertThat(admin.organizationsOf(SHARED, ownerId)).isEqualTo(1);
        assertThat(admin.organizationMembers(SHARED, tenants.get(gamma).identity().organizationId())).containsExactly(ownerId);
        // A second run is a no-op.
        deleteIdentity.run(tenants.get(beta), stub("delete-identity"));

        deleteIdentity.run(tenants.get(delta), stub("delete-identity"));
        assertThat(KeycloakProbe.adminGet("/" + SHARED + "/clients?clientId=api-" + delta)).isEmpty();
        deleteIdentity.run(tenants.get(delta), stub("delete-identity"));

        deleteIdentity.run(tenants.get(acme), stub("delete-identity"));
        assertThat(KeycloakProbe.admin("GET", "/" + realmOf(acme), null).status()).isEqualTo(404);
        assertThat(admin.realmExists(realmOf(acme))).isFalse();
        deleteIdentity.run(tenants.get(acme), stub("delete-identity"));
        assertThat(admin.realmExists(realmOf(acme))).isFalse();
    }

    /** The registry's history, steps and tenants as text: no credential may be in it. */
    private static String everythingTheRegistryKeeps() {
        return List.of("registry.tenant_history", "registry.tenant_step", "registry.tenant").stream()
                .map(table -> jdbc.sql("SELECT coalesce(string_agg(to_jsonb(t)::text, ' '), '') FROM " + table + " t")
                        .query(String.class).single())
                .collect(Collectors.joining(" "));
    }

    private static String everythingLogged() {
        return logs.list.stream().map(ILoggingEvent::getFormattedMessage).collect(Collectors.joining("\n"));
    }
}
