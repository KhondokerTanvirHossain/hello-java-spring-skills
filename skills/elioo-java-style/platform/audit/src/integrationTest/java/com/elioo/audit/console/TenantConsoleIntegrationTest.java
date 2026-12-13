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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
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
import com.elioo.audit.chain.ChainHash;
import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.chain.VerificationReport;
import com.elioo.audit.chain.VerificationReport.StreamResult;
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
            statement.executeUpdate("DELETE FROM audit.activity_record"
                    + " WHERE user_id IN ('acme-user', 'beta-user', 'plain-user', 'quiet-user')");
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
        return mappedLogin("mapped-" + UUID.randomUUID(), claims);
    }

    private static OAuth2AuthenticationToken mappedLogin(String subject, Map<String, Object> claims) {
        Map<String, Object> all = new java.util.HashMap<>(claims);
        all.put("sub", subject);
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
        // The links, not the text: acme's own ACCESS_REFUSED rows above name these paths, and acme reads them.
        MvcResult nav = fetch(tenancyMvc, "/audit", AUDITOR, ACME);
        assertThat(body(nav)).doesNotContain("href=\"/digests\"").doesNotContain("href=\"/quarantine\"");
        assertThat(body(fetch(tenancyMvc, "/audit", PLATFORM_AUDITOR, null, "tenant", ACME)))
                .contains("href=\"/digests\"").contains("href=\"/quarantine\"");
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
    @DisplayName("a console action about a tenant is a row of that tenant's console stream: an auditor with no tenant never"
            + " reads it, the tenant's own auditor sees who searched their data, another tenant does not")
    void consoleRowsAboutATenantAreThatTenants() throws Exception {
        String subject = UUID.randomUUID().toString();
        String snoop = "snoop-" + UUID.randomUUID();
        String platform = "platform-" + UUID.randomUUID();
        fetchAs(tenancyMvc, "/audit", snoop, AUDITOR, ACME, "subjectId", subject);
        fetchAs(tenancyMvc, "/activity", snoop, AUDITOR, ACME, "clientIp", "203.0.113.7");
        fetchAs(tenancyMvc, "/audit", platform, PLATFORM_AUDITOR, null, "tenant", ACME, "subjectId", subject);
        fetchAs(tenancyMvc, "/audit", platform, PLATFORM_AUDITOR, null, "tenant", "-", "subjectId", subject);

        // The tenant's reads, the platform-auditor's of that tenant too, are the tenant's; a read of no tenant is not.
        assertThat(consoleStreams(snoop, "SEARCH")).containsExactly(ACME + "/console|" + ACME, ACME + "/console|" + ACME);
        assertThat(consoleStreams(platform, "SEARCH")).containsExactly(ACME + "/console|" + ACME, "console|");
        String untenanted = body(fetch(tenancyMvc, "/audit", AUDITOR, null, "subjectId", subject));
        String untenantedConsole = body(fetch(tenancyMvc, "/audit", AUDITOR, null, "entityType", "console",
                "actor", snoop));
        String platformUntenanted = body(fetch(tenancyMvc, "/audit", PLATFORM_AUDITOR, null, "tenant", "-",
                "entityType", "console", "actor", snoop));
        String acme = body(fetch(tenancyMvc, "/audit", AUDITOR, ACME, "subjectId", subject));
        String beta = body(fetch(tenancyMvc, "/audit", AUDITOR, BETA, "entityType", "console", "actor", snoop));

        // A row's actor is its own cell; a page also repeats the search's own parameters, so the cell is what counts.
        // The platform-auditor's read of no tenant is a row of no tenant: the untenanted auditor reads it.
        assertThat(untenanted).doesNotContain(cell(snoop)).contains(cell(platform));
        assertThat(untenantedConsole).doesNotContain(cell(snoop)).doesNotContain("203.0.113.7");
        assertThat(platformUntenanted).doesNotContain(cell(snoop));
        assertThat(acme).contains(cell(snoop)).contains(cell(platform));
        assertThat(beta).doesNotContain(cell(snoop));
    }

    private static String cell(String value) {
        return "<td>" + value + "</td>";
    }

    @Test
    @DisplayName("a tenant user's sign-in, refusals and verify are rows of their tenant's console stream; an unusable claim's"
            + " refusal and an auditor's of no tenant stay in console")
    void signInRefusalAndVerifyFollowTheUsersTenant() throws Exception {
        String acmeAuditor = "own-" + UUID.randomUUID();
        String untenantedAuditor = "own-" + UUID.randomUUID();
        String oddClaim = "own-" + UUID.randomUUID();
        tenancy.publishEvent(new AuthenticationSuccessEvent(mappedLogin(acmeAuditor,
                Map.of("realm_access", Map.of("roles", List.of("auditor")), "tenant_id", ACME))));
        tenancy.publishEvent(new AuthenticationSuccessEvent(mappedLogin(untenantedAuditor,
                Map.of("realm_access", Map.of("roles", List.of("auditor"))))));
        fetchAs(tenancyMvc, "/audit", acmeAuditor, AUDITOR, ACME, "tenant", BETA);
        tenancyMvc.perform(as(post("/verify").with(csrf()), acmeAuditor, AUDITOR, ACME)).andReturn();
        fetchAs(tenancyMvc, "/audit", oddClaim, AUDITOR, "Acme Co");

        assertThat(consoleStreams(acmeAuditor, "SIGN_IN")).containsExactly(ACME + "/console|" + ACME);
        assertThat(consoleStreams(acmeAuditor, "ACCESS_REFUSED")).containsExactly(ACME + "/console|" + ACME);
        assertThat(consoleStreams(acmeAuditor, "VERIFY")).containsExactly(ACME + "/console|" + ACME);
        assertThat(consoleStreams(untenantedAuditor, "SIGN_IN")).containsExactly("console|");
        assertThat(consoleStreams(oddClaim, "ACCESS_REFUSED")).containsExactly("console|");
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
        // The sign-in was on acme's realm: its refusal is acme's.
        assertThat(consoleStreams(subject, "SIGN_IN_REFUSED")).containsOnly(ACME + "/console|" + ACME);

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

    @Test
    @DisplayName("the platform-auditor's verify of an entity reads the tenant they pick and is that tenant's row, with the"
            + " entity; without a pick it is refused with no row; - reads the rows of no tenant, a row of console")
    void platformAuditorsEntityVerifyIsThePickedTenants() throws Exception {
        UUID acmeEntity = UUID.randomUUID();
        tenancy.getBean(AuditEventStore.class).append(ACME + "/appointment.audit.v1:0", ACME,
                new IncomingAuditEvent(UUID.randomUUID(), "appointment", "1.4.0", "AcmeVerified", acmeEntity,
                        UUID.randomUUID(), "UPDATED", "user-1", "USER", List.of("patient"), Instant.now(), null, null,
                        JSON.readTree("{}"), null));
        String platform = "pv-" + UUID.randomUUID();

        MvcResult picked = verifyEntity(platform, ACME, acmeEntity);
        MvcResult none = verifyEntity(platform, null, acmeEntity);
        MvcResult untenanted = verifyEntity(platform, "-", acmeEntity);

        assertThat(picked.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(picked)).contains(ACME + "/appointment.audit.v1:0");
        assertThat(none.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(none)).contains("Invalid fields: tenant").doesNotContain(ACME + "/");
        assertThat(body(untenanted)).contains("NO ROWS FOUND");
        assertThat(consoleStreams(platform, "VERIFY")).containsExactly(ACME + "/console|" + ACME, "console|");
        assertThat(consoleQueries(platform, "VERIFY").getFirst()).contains("\"scope\": \"entity\"")
                .contains("\"tenant\": \"" + ACME + "\"").contains("\"entityId\": \"" + acmeEntity + "\"");
        assertThat(body(fetch(tenancyMvc, "/verify", PLATFORM_AUDITOR, null))).contains("name=\"tenant\"");
        assertThat(body(fetch(tenancyMvc, "/verify", AUDITOR, ACME))).doesNotContain("name=\"tenant\"");
    }

    private static MvcResult verifyEntity(String subject, String tenant, UUID entityId) throws Exception {
        MockHttpServletRequestBuilder request = post("/verify").with(csrf()).param("entityType", "AcmeVerified")
                .param("entityId", entityId.toString());
        if (tenant != null) {
            request.param("tenant", tenant);
        }
        return tenancyMvc.perform(as(request, subject, PLATFORM_AUDITOR, null)).andReturn();
    }

    @Test
    @DisplayName("a tenant the service has never seen is refused to the platform-auditor before anything is written: 400"
            + " on search, activity, export and verify, no row and no <slug>/console stream; a tenant known by its"
            + " activity alone is read")
    void platformAuditorsUnknownTenantIsRefused() throws Exception {
        String platform = "typo-" + UUID.randomUUID();
        String typo = ACME + "-typo";
        for (String path : List.of("/audit", "/activity", "/audit/export.csv")) {
            MvcResult refused = fetchAs(tenancyMvc, path, platform, PLATFORM_AUDITOR, null, "tenant", typo);
            assertThat(refused.getResponse().getStatus()).as(path).isEqualTo(400);
        }
        MvcResult verify = tenancyMvc.perform(as(post("/verify").with(csrf()).param("entityType", ACME_ENTITY)
                .param("entityId", UUID.randomUUID().toString()).param("tenant", typo), platform, PLATFORM_AUDITOR, null))
                .andReturn();

        assertThat(verify.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(verify)).contains("Invalid fields: tenant");
        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE actor = ?", platform)).isZero();
        assertThat(count("SELECT count(*) FROM audit.stream_head WHERE stream LIKE ?", typo + "/%")).isZero();

        tenancy.getBean(ActivityStore.class).insertAll(List.of(activity("quiet-user")), List.of(ACME + "-quiet"));
        MvcResult quiet = fetch(tenancyMvc, "/activity", PLATFORM_AUDITOR, null, "tenant", ACME + "-quiet");
        assertThat(quiet.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(quiet)).contains("quiet-user");
    }

    @Test
    @DisplayName("two console writers on one tenant's console stream at once keep one unforked chain: seqs 1..n, each row"
            + " chained to the one before, the head at the last, and the tenant's verify intact")
    void concurrentConsoleWritesKeepOneChain() throws Exception {
        String race = "tcon-race";
        int each = 20;
        ConsoleAuditor auditor = tenancy.getBean(ConsoleAuditor.class);
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService writers = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (String actor : List.of("racer-a", "racer-b")) {
                done.add(writers.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    for (int i = 0; i < each; i++) {
                        auditor.record(ConsoleAuditor.Action.SEARCH, race, actor, List.of("auditor"), null,
                                Map.of("i", String.valueOf(i)));
                    }
                    return null;
                }));
            }
            for (Future<?> writer : done) {
                writer.get(60, TimeUnit.SECONDS);
            }
        } finally {
            writers.shutdownNow();
        }

        List<String> chain = new ArrayList<>();
        try (Connection connection = AuditDatabase.asRuntime();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT seq, prev_hash, hash FROM audit.audit_event WHERE stream = ? ORDER BY seq")) {
            statement.setString(1, race + "/console");
            try (ResultSet rs = statement.executeQuery()) {
                String previous = ChainHash.GENESIS;
                while (rs.next()) {
                    assertThat(rs.getLong("seq")).isEqualTo(chain.size() + 1L);
                    assertThat(rs.getString("prev_hash")).as("seq %d", rs.getLong("seq")).isEqualTo(previous);
                    previous = rs.getString("hash");
                    chain.add(previous);
                }
            }
        }
        assertThat(chain).hasSize(2 * each);
        assertThat(count("SELECT count(*) FROM audit.stream_head WHERE stream = ? AND last_seq = " + 2 * each
                + " AND last_hash = '" + chain.getLast() + "'", race + "/console")).isEqualTo(1);
        VerificationReport report = tenancy.getBean(ChainVerifier.class).verifyTenant(race);
        assertThat(report.intact()).as(report.toString()).isTrue();
        assertThat(report.streams()).containsExactly(new StreamResult(race + "/console", 2 * each, null, null));
    }

    private static long count(String sql, String parameter) throws SQLException {
        try (Connection connection = AuditDatabase.asRuntime();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, parameter);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static String queryOfExportBy(String actor) throws SQLException {
        return consoleQueries(actor, "EXPORT").getFirst();
    }

    /**
     * The {@code query.after} of every row of {@code action} by {@code actor} in a console stream: {@code console} or a
     * tenant's {@code <slug>/console}.
     */
    private static List<String> consoleQueries(String actor, String action) throws SQLException {
        return consoleRows("changes -> 'query' -> 'after'", actor, action);
    }

    /** {@code <stream>|<tenant_id>} of every row of {@code action} by {@code actor} in a console stream. */
    private static List<String> consoleStreams(String actor, String action) throws SQLException {
        return consoleRows("stream || '|' || coalesce(tenant_id, '')", actor, action);
    }

    private static List<String> consoleRows(String column, String actor, String action) throws SQLException {
        try (Connection connection = AuditDatabase.asRuntime();
             PreparedStatement statement = connection.prepareStatement("SELECT " + column + " FROM audit.audit_event"
                     + " WHERE (stream = 'console' OR stream LIKE '%/console') AND actor = ? AND action = ?"
                     + " ORDER BY occurred_at, seq")) {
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
