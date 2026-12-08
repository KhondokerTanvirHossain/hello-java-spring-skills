package com.elioo.audit.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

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
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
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
        MockHttpServletRequestBuilder request = get(path);
        for (int i = 0; i < params.length; i += 2) {
            request.param(params[i], params[i + 1]);
        }
        return mvc.perform(as(request, "auditor-" + UUID.randomUUID(), role, tenantClaim)).andReturn();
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
    @DisplayName("a tenant auditor cannot widen the search with a parameter: 403 and the refused page, in every way of asking")
    void tenantAuditorCannotWidenWithAParameter() throws Exception {
        for (String requested : List.of(BETA, "-", "")) {
            MvcResult audit = fetch(tenancyMvc, "/audit", AUDITOR, ACME, "tenant", requested);
            MvcResult activity = fetch(tenancyMvc, "/activity", AUDITOR, ACME, "tenant", requested);
            MvcResult export = fetch(tenancyMvc, "/audit/export.csv", AUDITOR, ACME, "tenant", requested);

            for (MvcResult denied : List.of(audit, activity, export)) {
                assertThat(denied.getResponse().getStatus()).as(requested).isEqualTo(403);
                assertThat(body(denied)).as(requested).contains("You are signed in").doesNotContain(BETA_ENTITY);
            }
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
        MvcResult asPlatform = fetch(plainMvc, "/audit", PLATFORM_AUDITOR, null);

        for (MvcResult result : List.of(audit, asPlatform)) {
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            assertThat(body(result)).contains("OffAcmeThing").contains("OffPlainThing").doesNotContain("Tenant: ")
                    .doesNotContain("name=\"tenant\"");
        }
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
