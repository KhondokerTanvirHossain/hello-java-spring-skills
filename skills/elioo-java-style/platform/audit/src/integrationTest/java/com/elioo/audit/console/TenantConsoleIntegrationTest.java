package com.elioo.audit.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUserAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.AuditDatabase;
import com.elioo.audit.ingest.ActivityRecord;
import com.elioo.audit.ingest.IncomingAuditEvent;
import com.elioo.audit.store.ActivityStore;
import com.elioo.audit.store.AuditEventStore;

import tools.jackson.databind.json.JsonMapper;

/**
 * The console per tenant (R8), through the real entry point and MockMvc with {@code oidcLogin()} standing in for
 * the browser and the identity providers: a tenant auditor reads its tenant only, the platform-auditor one tenant at
 * a time, an auditor with no tenant the rows with none; with tenancy off the console shows everything as before.
 */
@DisplayName("Console per tenant")
class TenantConsoleIntegrationTest {

    private static final SimpleGrantedAuthority AUDITOR = new SimpleGrantedAuthority("ROLE_AUDITOR");
    private static final SimpleGrantedAuthority PLATFORM_AUDITOR = new SimpleGrantedAuthority("ROLE_PLATFORM-AUDITOR");
    private static final String ACME = "tcon-acme";
    private static final String BETA = "tcon-beta";
    private static final String ACME_ENTITY = "AcmeThing";
    private static final String BETA_ENTITY = "BetaThing";
    private static final String PLAIN_ENTITY = "PlainThing";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static ConfigurableApplicationContext tenancy;
    private static ConfigurableApplicationContext plain;
    private static MockMvc tenancyMvc;
    private static MockMvc plainMvc;
    private static Path digests;

    @BeforeAll
    static void start() throws IOException {
        digests = Files.createTempDirectory("tenant-console-digests");
        tenancy = AuditApplication.start(args("--AUDIT_TENANCY_ENABLED=true",
                "--AUDIT_TENANT_ISSUER_BASE_URI=http://idp.invalid/realms/",
                "--AUDIT_TENANT_EXPORT_DESTINATION=" + Files.createTempDirectory("tenant-console-exports").toUri()));
        plain = AuditApplication.start(args());
        tenancyMvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) tenancy).apply(springSecurity()).build();
        plainMvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) plain).apply(springSecurity()).build();
        AuditEventStore store = tenancy.getBean(AuditEventStore.class);
        store.append(ACME + "/appointment.audit.v1:0", ACME, event(ACME_ENTITY));
        store.append(BETA + "/appointment.audit.v1:0", BETA, event(BETA_ENTITY));
        store.append("tcon-plain.audit.v1:0", event(PLAIN_ENTITY));
        ActivityStore activity = tenancy.getBean(ActivityStore.class);
        activity.insertAll(List.of(activity("acme-user"), activity("beta-user"), activity("plain-user")),
                java.util.Arrays.asList(ACME, BETA, null));
    }

    @AfterAll
    static void stop() throws SQLException {
        tenancy.close();
        plain.close();
        // The database is shared with the other classes: leave no tenant rows behind.
        try (Connection owner = AuditDatabase.asOwner(); java.sql.Statement statement = owner.createStatement()) {
            statement.executeUpdate("DELETE FROM audit.audit_event WHERE stream LIKE 'tcon-%'");
            statement.executeUpdate("DELETE FROM audit.stream_head WHERE stream LIKE 'tcon-%'");
            statement.executeUpdate("DELETE FROM audit.activity_record WHERE user_id IN ('acme-user', 'beta-user', 'plain-user')");
        }
    }

    private static String[] args(String... extra) {
        List<String> all = new ArrayList<>();
        for (String arg : AuditDatabase.runArgs(extra)) {
            if (!arg.startsWith("--AUDIT_DIGEST_DESTINATION=")) {
                all.add(arg);
            }
        }
        all.add("--AUDIT_DIGEST_DESTINATION=" + digests.toUri());
        all.add("--server.port=0");
        all.add("--server.address=127.0.0.1");
        all.add("--spring.security.oauth2.client.provider.keycloak.issuer-uri=http://idp.invalid/realms/main");
        all.add("--AUDIT_CONSOLE_CLIENT_SECRET=test-secret");
        all.add("--spring.security.oauth2.client.provider.keycloak.authorization-uri=http://idp.invalid/auth");
        all.add("--spring.security.oauth2.client.provider.keycloak.token-uri=http://idp.invalid/token");
        all.add("--spring.security.oauth2.client.provider.keycloak.jwk-set-uri=http://idp.invalid/certs");
        return all.toArray(String[]::new);
    }

    private static IncomingAuditEvent event(String entityType) {
        return new IncomingAuditEvent(UUID.randomUUID(), "appointment", "1.4.0", entityType, UUID.randomUUID(),
                UUID.randomUUID(), "UPDATED", "user-1", "USER", List.of("patient"), Instant.now(), null, null,
                JSON.readTree("{}"), null);
    }

    private static ActivityRecord activity(String user) {
        return new ActivityRecord(Instant.now(), user, "GET", "/appointments", 200, 12, null, "10.0.0.1", "1.0",
                "ios", "gateway-0");
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, String subject,
            SimpleGrantedAuthority role, String tenantClaim) {
        return request.with(oidcLogin().idToken(token -> {
            token.subject(subject);
            if (tenantClaim != null) {
                token.claim("tenant_id", tenantClaim);
            }
        }).authorities(role));
    }

    private static MvcResult fetch(MockMvc mvc, String path, SimpleGrantedAuthority role, String tenantClaim,
            String... params) throws Exception {
        return fetchAs(mvc, path, "auditor-" + UUID.randomUUID(), role, tenantClaim, params);
    }

    private static MvcResult fetchAs(MockMvc mvc, String path, String subject, SimpleGrantedAuthority role,
            String tenantClaim, String... params) throws Exception {
        MockHttpServletRequestBuilder request = get(path);
        for (int i = 0; i < params.length; i += 2) {
            request.param(params[i], params[i + 1]);
        }
        return mvc.perform(as(request, subject, role, tenantClaim)).andReturn();
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a tenant auditor sees its tenant's audit rows and activity, and no other tenant's, and none without a tenant")
    void tenantAuditorSeesOnlyItsTenant() throws Exception {
        MvcResult audit = fetch(tenancyMvc, "/audit", AUDITOR, ACME);
        MvcResult activity = fetch(tenancyMvc, "/activity", AUDITOR, ACME);

        assertThat(audit.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(audit)).contains(ACME_ENTITY).doesNotContain(BETA_ENTITY).doesNotContain(PLAIN_ENTITY)
                .contains("Tenant: " + ACME);
        assertThat(body(activity)).contains("acme-user").doesNotContain("beta-user").doesNotContain("plain-user");
        assertThat(body(fetch(tenancyMvc, "/audit", AUDITOR, ACME, "tenant", ACME))).contains(ACME_ENTITY);
    }

    @Test
    @DisplayName("a tenant auditor cannot widen the search with a parameter: 403 and the refused page, in every way of"
            + " asking, and each refusal is an ACCESS_REFUSED row naming the path and the tenant asked for")
    void tenantAuditorCannotWidenWithAParameter() throws Exception {
        for (String requested : List.of(BETA, "-", "")) {
            String subject = "widen-" + UUID.randomUUID();
            MvcResult audit = fetchAs(tenancyMvc, "/audit", subject, AUDITOR, ACME, "tenant", requested);
            MvcResult activity = fetchAs(tenancyMvc, "/activity", subject, AUDITOR, ACME, "tenant", requested);
            MvcResult export = fetchAs(tenancyMvc, "/audit/export.csv", subject, AUDITOR, ACME, "tenant", requested);

            for (MvcResult denied : List.of(audit, activity, export)) {
                assertThat(denied.getResponse().getStatus()).as(requested).isEqualTo(403);
                assertThat(body(denied)).as(requested).contains("You are signed in").contains("has been recorded")
                        .doesNotContain(BETA_ENTITY);
            }
            List<String> refusals = consoleQueries(subject, "ACCESS_REFUSED");
            assertThat(refusals).as(requested).hasSize(3);
            assertThat(refusals.get(0)).contains("\"path\": \"/audit\"");
            assertThat(refusals.get(1)).contains("\"path\": \"/activity\"");
            assertThat(refusals.get(2)).contains("\"path\": \"/audit/export.csv\"");
            assertThat(refusals).allSatisfy(row -> assertThat(row).contains("\"tenant\": \"" + requested + "\"")
                    .contains("\"reason\": \"another tenant's rows\""));
            assertThat(consoleQueries(subject, "SEARCH")).as("no search ran").isEmpty();
        }
    }

    @Test
    @DisplayName("the platform-auditor must pick a tenant, then sees that one only; - is the rows with no tenant")
    void platformAuditorMustPickATenant() throws Exception {
        MvcResult none = fetch(tenancyMvc, "/audit", PLATFORM_AUDITOR, null);
        MvcResult acme = fetch(tenancyMvc, "/audit", PLATFORM_AUDITOR, null, "tenant", ACME);
        MvcResult beta = fetch(tenancyMvc, "/activity", PLATFORM_AUDITOR, null, "tenant", BETA);
        MvcResult untenanted = fetch(tenancyMvc, "/audit", PLATFORM_AUDITOR, null, "tenant", "-");
        MvcResult odd = fetch(tenancyMvc, "/audit", PLATFORM_AUDITOR, null, "tenant", "No Slug;--");

        assertThat(none.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(none)).contains("Invalid fields: tenant").doesNotContain(ACME_ENTITY).contains("name=\"tenant\"");
        assertThat(odd.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(acme)).contains(ACME_ENTITY).doesNotContain(BETA_ENTITY).doesNotContain(PLAIN_ENTITY);
        assertThat(body(beta)).contains("beta-user").doesNotContain("acme-user");
        assertThat(body(untenanted)).contains(PLAIN_ENTITY).doesNotContain(ACME_ENTITY).doesNotContain(BETA_ENTITY);
    }

    @Test
    @DisplayName("an auditor with no tenant_id sees the rows with no tenant only")
    void untenantedAuditorSeesOnlyUntenantedRows() throws Exception {
        MvcResult audit = fetch(tenancyMvc, "/audit", AUDITOR, null);
        MvcResult widened = fetch(tenancyMvc, "/audit", AUDITOR, null, "tenant", ACME);

        assertThat(body(audit)).contains(PLAIN_ENTITY).doesNotContain(ACME_ENTITY).doesNotContain(BETA_ENTITY);
        assertThat(body(fetch(tenancyMvc, "/activity", AUDITOR, null))).contains("plain-user")
                .doesNotContain("acme-user");
        assertThat(widened.getResponse().getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("with tenancy off the console shows everything, as today, and asks for no tenant")
    void tenancyOffShowsEverythingAsToday() throws Exception {
        AuditEventStore store = plain.getBean(AuditEventStore.class);
        store.append(ACME + "/appointment.audit.v1:1", ACME, event("OffAcmeThing"));
        store.append("tcon-off.audit.v1:0", event("OffPlainThing"));

        MvcResult audit = fetch(plainMvc, "/audit", AUDITOR, "acme");

        assertThat(audit.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(audit)).contains("OffAcmeThing").contains("OffPlainThing").doesNotContain("Tenant: ")
                .doesNotContain("name=\"tenant\"");
        // The platform-auditor role means nothing with tenancy off: only AUDITOR is admitted, as before tenancy.
        assertThat(fetch(plainMvc, "/audit", PLATFORM_AUDITOR, null).getResponse().getStatus()).isEqualTo(403);
        assertThat(fetch(plainMvc, "/digests", PLATFORM_AUDITOR, null).getResponse().getStatus()).isEqualTo(403);
        assertThat(fetch(plainMvc, "/audit", AUDITOR, null, "tenant", "anything").getResponse().getStatus())
                .isEqualTo(200);
    }

    @Test
    @DisplayName("the CSV export is scoped as the search is, and the tenant is in the self-audit row's query")
    void csvExportIsScoped() throws Exception {
        String auditor = "csv-auditor-" + UUID.randomUUID();
        MvcResult started = tenancyMvc.perform(as(get("/audit/export.csv"), auditor, AUDITOR, ACME)).andReturn();
        String csv = body(tenancyMvc.perform(asyncDispatch(started)).andReturn());
        String platformCsv = body(tenancyMvc.perform(asyncDispatch(tenancyMvc.perform(
                as(get("/audit/export.csv").param("tenant", BETA), "p-" + UUID.randomUUID(), PLATFORM_AUDITOR, null))
                .andReturn())).andReturn());

        assertThat(csv).contains(ACME_ENTITY).doesNotContain(BETA_ENTITY).doesNotContain(PLAIN_ENTITY);
        assertThat(csv.split("\r\n")[0]).contains("tenant=" + ACME);
        assertThat(platformCsv).contains(BETA_ENTITY).doesNotContain(ACME_ENTITY);
        assertThat(queryOfExportBy(auditor)).contains("\"tenant\": \"" + ACME + "\"");
    }

    @Test
    @DisplayName("the platform-auditor role as the login really delivers it (on the token, not the principal) is a platform scope")
    void platformAuditorFromMappedRolesOnTheToken() throws Exception {
        MvcResult result = tenancyMvc.perform(get("/audit").param("tenant", ACME).with(authentication(mappedLogin(
                Map.of("realm_access", Map.of("roles", List.of("platform-auditor")))))))
                .andReturn();
        MvcResult noPick = tenancyMvc.perform(get("/audit").with(authentication(mappedLogin(
                Map.of("realm_access", Map.of("roles", List.of("platform-auditor")))))))
                .andReturn();
        MvcResult tenantUser = tenancyMvc.perform(get("/audit").with(authentication(mappedLogin(
                Map.of("realm_access", Map.of("roles", List.of("auditor")), "tenant_id", ACME))))).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(result)).contains(ACME_ENTITY).doesNotContain(BETA_ENTITY).contains("Platform auditor");
        assertThat(noPick.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(tenantUser)).contains(ACME_ENTITY).contains("Tenant: " + ACME);
    }

    private static OAuth2AuthenticationToken mappedLogin(Map<String, Object> claims) {
        Map<String, Object> all = new java.util.HashMap<>(claims);
        all.put("sub", "mapped-" + UUID.randomUUID());
        OidcIdToken token = new OidcIdToken("token", Instant.now(), Instant.now().plusSeconds(300), all);
        OidcUserAuthority authority = new OidcUserAuthority(token, null);
        return new OAuth2AuthenticationToken(new DefaultOidcUser(List.of(authority), token),
                new RealmRolesMapper().mapAuthorities(List.of(authority)), "keycloak");
    }

    @Test
    @DisplayName("a tenant_id claim that is present but unusable is refused, not read as no tenant: 403 and the refused page")
    void unusableTenantClaimIsRefused() throws Exception {
        for (String claim : List.of("-", " ", "Acme Co")) {
            for (SimpleGrantedAuthority role : List.of(AUDITOR, PLATFORM_AUDITOR)) {
                String subject = "claim-" + UUID.randomUUID();
                MvcResult result = fetchAs(tenancyMvc, "/audit", subject, role, claim, "tenant", "-");
                assertThat(result.getResponse().getStatus()).as(claim).isEqualTo(403);
                assertThat(body(result)).as(claim).contains("You are signed in").doesNotContain(PLAIN_ENTITY);
                assertThat(consoleQueries(subject, "ACCESS_REFUSED")).as(claim).singleElement().asString()
                        .contains("\"reason\": \"an unusable tenant claim\"");
            }
        }
    }

    @Test
    @DisplayName("a tenant auditor is refused the platform's pages: digests (list, download, write) and quarantine; the platform-auditor is not")
    void tenantAuditorCannotReachPlatformPages() throws Exception {
        String digest = "/digests/audit-heads-20260101T000000Z.json";
        for (String path : List.of("/digests", digest, "/quarantine")) {
            String subject = "platform-page-" + UUID.randomUUID();
            assertThat(fetchAs(tenancyMvc, path, subject, AUDITOR, ACME).getResponse().getStatus()).as(path).isEqualTo(403);
            assertThat(fetch(tenancyMvc, path, AUDITOR, null).getResponse().getStatus()).as(path).isEqualTo(403);
            assertThat(consoleQueries(subject, "ACCESS_REFUSED")).as(path).singleElement().asString()
                    .contains("\"path\": \"" + path + "\"").contains("\"reason\": \"a platform page\"");
        }
        MvcResult write = tenancyMvc.perform(as(post("/digests").with(csrf()), "w-" + UUID.randomUUID(), AUDITOR, ACME))
                .andReturn();
        assertThat(write.getResponse().getStatus()).isEqualTo(403);
        assertThat(body(write)).contains("You are signed in");

        assertThat(fetch(tenancyMvc, "/digests", PLATFORM_AUDITOR, null).getResponse().getStatus()).isEqualTo(200);
        assertThat(fetch(tenancyMvc, "/quarantine", PLATFORM_AUDITOR, null).getResponse().getStatus()).isEqualTo(200);
        MvcResult nav = fetch(tenancyMvc, "/audit", AUDITOR, ACME);
        assertThat(body(nav)).doesNotContain("/digests").doesNotContain("/quarantine");
        assertThat(body(fetch(tenancyMvc, "/audit", PLATFORM_AUDITOR, null, "tenant", ACME))).contains("/digests")
                .contains("/quarantine");
    }

    @Test
    @DisplayName("a tenant auditor's verify names only its own streams, and an entity of another tenant is not found;"
            + " the VERIFY row names the tenant verified")
    void tenantAuditorVerifiesOnlyItsOwnStreams() throws Exception {
        UUID betaEntity = UUID.randomUUID();
        tenancy.getBean(AuditEventStore.class).append(BETA + "/appointment.audit.v1:0", BETA,
                new IncomingAuditEvent(UUID.randomUUID(), "appointment", "1.4.0", "BetaVerified", betaEntity,
                        UUID.randomUUID(), "UPDATED", "user-1", "USER", List.of("patient"), Instant.now(), null, null,
                        JSON.readTree("{}"), null));

        String acmeAuditor = "v-" + UUID.randomUUID();
        String untenantedAuditor = "v-" + UUID.randomUUID();
        String all = body(tenancyMvc.perform(as(post("/verify").with(csrf()), acmeAuditor, AUDITOR, ACME)).andReturn());
        String untenanted = body(tenancyMvc.perform(as(post("/verify").with(csrf()), untenantedAuditor, AUDITOR,
                null)).andReturn());
        MvcResult otherEntity = tenancyMvc.perform(as(post("/verify").with(csrf())
                .param("entityType", "BetaVerified").param("entityId", betaEntity.toString()),
                "v-" + UUID.randomUUID(), AUDITOR, ACME)).andReturn();
        MvcResult ownEntity = tenancyMvc.perform(as(post("/verify").with(csrf())
                .param("entityType", "BetaVerified").param("entityId", betaEntity.toString()),
                "v-" + UUID.randomUUID(), AUDITOR, BETA)).andReturn();

        assertThat(all).contains(ACME + "/appointment.audit.v1:0").doesNotContain(BETA + "/").doesNotContain("tcon-plain")
                .doesNotContain("<td>console</td>");
        assertThat(untenanted).contains("tcon-plain.audit.v1:0").doesNotContain(ACME + "/").doesNotContain(BETA + "/");
        assertThat(body(otherEntity)).contains("NO ROWS FOUND").doesNotContain(BETA + "/");
        assertThat(body(ownEntity)).contains(BETA + "/appointment.audit.v1:0");
        // The row says what was verified: the tenant's streams, or the untenanted ones, never "all".
        assertThat(consoleQueries(acmeAuditor, "VERIFY")).singleElement().asString()
                .contains("\"scope\": \"tenant\"").contains("\"tenant\": \"" + ACME + "\"");
        assertThat(consoleQueries(untenantedAuditor, "VERIFY")).singleElement().asString()
                .contains("\"scope\": \"untenanted\"").contains("\"tenant\": \"-\"");
    }

    @Test
    @DisplayName("a search is recorded with its tenant in the query")
    void searchRecordsTheTenant() throws Exception {
        String auditor = "search-auditor-" + UUID.randomUUID();
        tenancyMvc.perform(as(get("/audit"), auditor, AUDITOR, ACME)).andReturn();

        assertThat(consoleQueries(auditor, "SEARCH")).singleElement().asString().contains("\"tenant\": \"" + ACME + "\"");
    }

    @Test
    @DisplayName("a sign-in on tenant-<slug> whose ID token names another tenant is refused, and recorded as SIGN_IN_REFUSED")
    void signInWithMismatchedTenantClaimRefused() throws Exception {
        ConsoleAuditor auditor = tenancy.getBean(ConsoleAuditor.class);
        boolean[] delegated = {false};
        TenantSignInCheck check = new TenantSignInCheck(request -> {
            delegated[0] = true;
            return new DefaultOidcUser(List.of(AUDITOR), request.getIdToken());
        }, auditor);
        String subject = "mismatch-" + UUID.randomUUID();

        assertThatThrownBy(() -> check.loadUser(request("tenant-" + ACME, subject, BETA)))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .satisfies(e -> assertThat(((OAuth2AuthenticationException) e).getError().getErrorCode())
                        .isEqualTo("tenant_mismatch"));
        assertThatThrownBy(() -> check.loadUser(request("tenant-" + ACME, subject, null)))
                .isInstanceOf(OAuth2AuthenticationException.class);
        assertThat(delegated[0]).isFalse();
        assertThat(consoleQueries(subject, "SIGN_IN_REFUSED")).hasSize(2);

        assertThat(check.loadUser(request("tenant-" + ACME, "ok-" + subject, ACME))).isNotNull();
        assertThat(check.loadUser(request("keycloak", "main-" + subject, null))).isNotNull();
        assertThat(delegated[0]).isTrue();
        assertThat(consoleQueries("ok-" + subject, "SIGN_IN_REFUSED")).isEmpty();
    }

    private static OidcUserRequest request(String registrationId, String subject, String tenantClaim) {
        ClientRegistration registration = ClientRegistration.withRegistrationId(registrationId)
                .clientId("audit").authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("http://localhost/login/oauth2/code/" + registrationId)
                .authorizationUri("http://idp.invalid/auth").tokenUri("http://idp.invalid/token").build();
        Map<String, Object> claims = new java.util.HashMap<>(Map.of("sub", subject));
        if (tenantClaim != null) {
            claims.put("tenant_id", tenantClaim);
        }
        OidcIdToken idToken = new OidcIdToken("id-token", Instant.now(), Instant.now().plusSeconds(300), claims);
        OAuth2AccessToken accessToken = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "access",
                Instant.now(), Instant.now().plusSeconds(300));
        return new OidcUserRequest(registration, accessToken, idToken);
    }

    private static String queryOfExportBy(String actor) throws SQLException {
        return consoleQueries(actor, "EXPORT").getFirst();
    }

    /** The console stream's {@code query.after} of every row of {@code action} by {@code actor}. */
    private static List<String> consoleQueries(String actor, String action) throws SQLException {
        try (Connection connection = AuditDatabase.asRuntime();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT changes -> 'query' -> 'after' FROM audit.audit_event
                     WHERE stream = 'console' AND actor = ? AND action = ? ORDER BY seq""")) {
            statement.setString(1, actor);
            statement.setString(2, action);
            List<String> rows = new ArrayList<>();
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(rs.getString(1));
                }
            }
            return rows;
        }
    }
}
