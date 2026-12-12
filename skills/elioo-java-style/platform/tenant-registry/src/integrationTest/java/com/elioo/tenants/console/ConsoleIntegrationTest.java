package com.elioo.tenants.console;

import static com.elioo.tenants.tenant.TenantFixtures.request;
import static com.elioo.tenants.tenant.TenantFixtures.slug;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.elioo.tenants.api.ApiTestBase;
import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.messaging.CommandResult;
import com.elioo.tenants.tenant.CommandResultStore;
import com.elioo.tenants.tenant.Identity;
import com.elioo.tenants.tenant.NewTenantRequest;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantHistory;
import com.elioo.tenants.tenant.TenantHistory.HistoryRow;
import com.elioo.tenants.tenant.TenantStatus;
import com.elioo.tenants.tenant.TenantStore;

/**
 * The registry's console (T§5.5), through the real security chains and MockMvc, with {@code oidcLogin()} standing in for the
 * browser and the identity provider. The identity provider's admin client is a mock: what it does is IdentityIntegrationTest's.
 */
@DisplayName("Registry console")
class ConsoleIntegrationTest extends ApiTestBase {

    private static final SimpleGrantedAuthority PLATFORM_ADMIN = new SimpleGrantedAuthority("ROLE_PLATFORM-ADMIN");

    @Autowired
    private TenantChange change;
    @Autowired
    private TenantStore store;
    @Autowired
    private TenantHistory history;
    @Autowired
    private CommandResultStore results;
    @Autowired
    private RegistryProperties settings;
    @Autowired
    private Clock clock;

    private static RequestPostProcessor signedIn(String username, SimpleGrantedAuthority... roles) {
        return oidcLogin().idToken(token -> token.subject("sub-" + username).claim("preferred_username", username))
                .authorities(roles);
    }

    private static RequestPostProcessor alice() {
        return signedIn("alice", PLATFORM_ADMIN);
    }

    private String newTenant() {
        String id = slug();
        change.create(request(id).toTenant(settings, clock), "setup");
        return id;
    }

    private String activeTenant() {
        String id = newTenant();
        jdbc.sql("UPDATE registry.tenant SET status = 'active', realm = :realm WHERE id = :id").param("realm", "t-" + id)
                .param("id", id).update();
        jdbc.sql("UPDATE registry.tenant_step SET state = 'done', finished_at = now() WHERE tenant_id = :id").param("id", id).update();
        return id;
    }

    private void setStep(String id, String process, String step, String state, String error) {
        jdbc.sql("UPDATE registry.tenant_step SET state = :state, error = :error WHERE tenant_id = :id AND process = :process"
                + " AND step = :step").param("state", state).param("error", error).param("id", id).param("process", process)
                .param("step", step).update();
    }

    private String page(String path) throws Exception {
        return mvc.perform(get(path).with(alice())).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("an anonymous browser is sent to sign in")
    void anonymousIsRedirectedToSignIn() throws Exception {
        mvc.perform(get("/tenants")).andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/oauth2/authorization/keycloak"));
        mvc.perform(get("/tenants/anything")).andExpect(status().is3xxRedirection());
    }

    @Test
    @DisplayName("a signed-in user without platform-admin is 403 on every console path")
    void withoutPlatformAdminIs403() throws Exception {
        String id = newTenant();
        for (RequestPostProcessor who : List.of(signedIn("mallory", new SimpleGrantedAuthority("ROLE_AUDITOR")), signedIn("nobody"))) {
            mvc.perform(get("/tenants").with(who)).andExpect(status().isForbidden());
            mvc.perform(get("/tenants/new").with(who)).andExpect(status().isForbidden());
            mvc.perform(get("/tenants/" + id).with(who)).andExpect(status().isForbidden());
            mvc.perform(post("/tenants/" + id + "/suspend").param("reason", "x").with(who).with(csrf())).andExpect(status().isForbidden());
        }
        assertThat(store.get(id).status()).isEqualTo(TenantStatus.PROVISIONING);
    }

    @Test
    @DisplayName("the API stays a resource server: no token is 401 JSON, never a sign-in redirect; health is open")
    void apiStaysResourceServerOnly() throws Exception {
        mvc.perform(get("/api/tenants")).andExpect(status().isUnauthorized()).andExpect(header().doesNotExist("Location"))
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
        mvc.perform(post("/api/tenants/x/suspend")).andExpect(status().isUnauthorized()).andExpect(header().doesNotExist("Location"));
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mvc.perform(get("/something-else")).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("a console page is denied framing and sniffing, and allows no inline script or style")
    void pagesCarryTheSecurityHeaders() throws Exception {
        mvc.perform(get("/tenants").with(alice())).andExpect(status().isOk())
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", containsString("script-src 'self'")))
                .andExpect(header().string("Content-Security-Policy", containsString("frame-ancestors 'none'")))
                .andExpect(header().string("Content-Security-Policy", not(containsString("unsafe"))));
    }

    @Test
    @DisplayName("the list shows each tenant's status and current step, and filters by status")
    void listFiltersByStatus() throws Exception {
        String provisioning = newTenant();
        String active = activeTenant();

        String all = page("/tenants");
        assertThat(all).contains(provisioning).contains(active);
        String onlyActive = page("/tenants?status=active");
        assertThat(onlyActive).contains(active).doesNotContain(provisioning);
        String onlyProvisioning = page("/tenants?status=provisioning");
        assertThat(onlyProvisioning).contains(provisioning).doesNotContain(active).contains("identity");
        mvc.perform(get("/tenants?status=nonsense").with(alice())).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("the create form shows each violation beside its field, keeps what was typed, and creates nothing")
    void createFormShowsViolationsPerField() throws Exception {
        String body = mvc.perform(post("/tenants").with(alice()).with(csrf()).param("id", "a--b").param("name", ""))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(body).contains("data-for=\"id\"").contains("data-for=\"name\"").contains("data-for=\"modes\"")
                .contains("must be a slug").contains("value=\"a--b\"");
        assertThat(store.find("a--b")).isEmpty();

        // A yes/no that is neither is refused, never read as "no export".
        String unsure = slug();
        String refused = mvc.perform(post("/tenants").with(alice()).with(csrf()).param("id", unsure).param("name", "Clinic " + unsure)
                .param("modes", "realm").param("firstAdminUsername", "admin").param("firstAdminEmail", "admin@" + unsure + ".example.org")
                .param("exportRequired", "yes"))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(refused).contains("data-for=\"offboarding.exportRequired\"").contains("must be true or false");
        assertThat(store.find(unsure)).isEmpty();

        String id = slug();
        mvc.perform(post("/tenants").with(alice()).with(csrf()).param("id", id).param("name", "Clinic " + id)
                .param("modes", "realm").param("firstAdminUsername", "admin").param("firstAdminEmail", "admin@" + id + ".example.org"))
                .andExpect(status().isSeeOther()).andExpect(redirectedUrl("/tenants/" + id + "?notice=created"));
        assertThat(store.get(id).status()).isEqualTo(TenantStatus.PROVISIONING);
        assertThat(history.of(id)).extracting(HistoryRow::actor).containsOnly("alice");
        mvc.perform(post("/tenants").with(alice()).with(csrf()).param("id", id).param("name", "Again").param("modes", "realm")
                .param("firstAdminUsername", "admin").param("firstAdminEmail", "admin@" + id + ".example.org"))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("the detail shows a failed step with its error")
    void detailShowsFailedStepWithError() throws Exception {
        String id = newTenant();
        setStep(id, "provision", "identity", "failed", "realm refused: HTTP 409");

        String body = page("/tenants/" + id);

        assertThat(body).contains("identity").contains("failed").contains("realm refused: HTTP 409").contains(id);
        mvc.perform(get("/tenants/nope-" + slug()).with(alice())).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("the retry button shows only when a step failed, and a POST retries it as the signed-in user")
    void retryButtonOnlyWhenAStepFailed() throws Exception {
        String id = newTenant();
        assertThat(page("/tenants/" + id)).doesNotContain("/tenants/" + id + "/retry");
        mvc.perform(post("/tenants/" + id + "/retry").with(alice()).with(csrf())).andExpect(status().isConflict());

        setStep(id, "provision", "identity", "failed", "boom");
        assertThat(page("/tenants/" + id)).contains("/tenants/" + id + "/retry");

        mvc.perform(post("/tenants/" + id + "/retry").with(alice()).with(csrf())).andExpect(status().isSeeOther())
                .andExpect(redirectedUrl("/tenants/" + id + "?notice=retried"));
        assertThat(jdbc.sql("SELECT state FROM registry.tenant_step WHERE tenant_id = :id AND step = 'identity'").param("id", id)
                .query(String.class).single()).isEqualTo("pending");
        assertThat(history.of(id)).filteredOn(row -> row.action().equals("retried")).extracting(HistoryRow::actor).containsExactly("alice");
    }

    @Test
    @DisplayName("suspend needs a reason, resume follows it, and the buttons follow the status")
    void suspendAndResume() throws Exception {
        String id = activeTenant();
        assertThat(page("/tenants/" + id)).contains("/tenants/" + id + "/suspend").doesNotContain("/tenants/" + id + "/resume");

        mvc.perform(post("/tenants/" + id + "/suspend").with(alice()).with(csrf()).param("reason", " ")).andExpect(status().isBadRequest());
        mvc.perform(post("/tenants/" + id + "/suspend").with(alice()).with(csrf()).param("reason", "unpaid invoice"))
                .andExpect(status().isSeeOther());
        assertThat(store.get(id).statusReason()).isEqualTo("unpaid invoice");
        assertThat(page("/tenants/" + id)).contains("/tenants/" + id + "/resume").doesNotContain("/tenants/" + id + "/suspend\"")
                .contains("unpaid invoice");

        mvc.perform(post("/tenants/" + id + "/resume").with(alice()).with(csrf())).andExpect(status().isSeeOther());
        assertThat(store.get(id).status()).isEqualTo(TenantStatus.ACTIVE);
    }

    @Test
    @DisplayName("offboarding needs the tenant's id typed, and nothing changes without it")
    void offboardNeedsTheTypedId() throws Exception {
        String id = activeTenant();

        mvc.perform(post("/tenants/" + id + "/offboard").with(alice()).with(csrf()).param("confirm", "wrong"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/tenants/" + id + "/offboard").with(alice()).with(csrf())).andExpect(status().isBadRequest());
        assertThat(store.get(id).status()).isEqualTo(TenantStatus.ACTIVE);

        mvc.perform(post("/tenants/" + id + "/offboard").with(alice()).with(csrf()).param("confirm", id))
                .andExpect(status().isSeeOther());
        assertThat(store.get(id).status()).isEqualTo(TenantStatus.OFFBOARDING);
        assertThat(history.of(id)).filteredOn(row -> row.action().equals("offboarding-started")).extracting(HistoryRow::actor)
                .containsExactly("alice");
    }

    @Test
    @DisplayName("the hand-over button shows while the step waits, and a POST confirms it with the note")
    void handoverWhileWaiting() throws Exception {
        String id = activeTenant();
        change.offboard(id, "setup");
        assertThat(page("/tenants/" + id)).doesNotContain("/tenants/" + id + "/handover");

        setStep(id, "offboard", "handover", "waiting", null);
        assertThat(page("/tenants/" + id)).contains("/tenants/" + id + "/handover");

        mvc.perform(post("/tenants/" + id + "/handover").with(alice()).with(csrf()).param("note", "sent by courier"))
                .andExpect(status().isSeeOther());
        assertThat(store.get(id).handedOverAt()).isNotNull();
        assertThat(history.of(id)).filteredOn(row -> row.action().equals("handed-over")).hasSize(1);
    }

    @Test
    @DisplayName("the skip-export button shows only when the export failed, and a POST skips it with the typed reason")
    void skipExportOnlyWhenTheExportFailed() throws Exception {
        String id = activeTenant();
        change.offboard(id, "setup");
        assertThat(page("/tenants/" + id)).doesNotContain("/tenants/" + id + "/export/skip");
        mvc.perform(post("/tenants/" + id + "/export/skip").with(alice()).with(csrf()).param("reason", "gone"))
                .andExpect(status().isConflict());

        setStep(id, "offboard", "export", "failed", "export failed: appointment/clinic: SQLException");
        assertThat(page("/tenants/" + id)).contains("/tenants/" + id + "/export/skip").contains("Skip export");
        mvc.perform(post("/tenants/" + id + "/export/skip").with(alice()).with(csrf()).param("reason", " "))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/tenants/" + id + "/export/skip").with(alice()).param("reason", "gone")).andExpect(status().isForbidden());

        mvc.perform(post("/tenants/" + id + "/export/skip").with(alice()).with(csrf()).param("reason", "the tenant agreed"))
                .andExpect(status().isSeeOther()).andExpect(redirectedUrl("/tenants/" + id + "?notice=export-skipped"));
        assertThat(jdbc.sql("SELECT state FROM registry.tenant_step WHERE tenant_id = :id AND process = 'offboard' AND step = 'export'")
                .param("id", id).query(String.class).single()).isEqualTo("skipped");
        assertThat(history.of(id)).filteredOn(row -> row.action().equals("EXPORT_SKIPPED"))
                .extracting(HistoryRow::actor).containsExactly("alice");
        assertThat(page("/tenants/" + id)).doesNotContain("/tenants/" + id + "/export/skip");
    }

    @Test
    @DisplayName("a credential is shown once, in the POST answer, never cached, never in the history or on any later page")
    void credentialPageIsNoStoreAndNotInHistory() throws Exception {
        String id = slug();
        change.create(new NewTenantRequest(id, "Machines " + id, List.of("api-client"), null, null, null, null, null, null, null)
                .toTenant(settings, clock), "setup");
        jdbc.sql("UPDATE registry.tenant SET status = 'active' WHERE id = :id").param("id", id).update();
        jdbc.sql("UPDATE registry.tenant_step SET state = 'done', finished_at = now() WHERE tenant_id = :id").param("id", id).update();
        store.update(id, tenant -> tenant.withIdentity(new Identity(null, null, List.of("api-" + id))));
        assertThat(page("/tenants/" + id)).contains("/tenants/" + id + "/credential").doesNotContain("/first-admin/password");
        when(keycloak.rotateClientSecret(anyString(), anyString())).thenReturn("s3cret-value-123");

        String shown = mvc.perform(post("/tenants/" + id + "/credential").with(alice()).with(csrf())).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(content().string(containsString("s3cret-value-123"))).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        assertThat(shown).contains("api-" + id);
        List<HistoryRow> rows = history.of(id).stream().filter(row -> row.action().equals("CREDENTIAL_ISSUED")).toList();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).actor()).isEqualTo("alice");
        assertThat(rows.toString()).doesNotContain("s3cret-value-123");
        assertThat(page("/tenants/" + id)).doesNotContain("s3cret-value-123").contains("CREDENTIAL_ISSUED");
    }

    @Test
    @DisplayName("a POST without the CSRF token is 403 and does nothing")
    void postWithoutCsrfIs403() throws Exception {
        String id = activeTenant();

        mvc.perform(post("/tenants/" + id + "/suspend").with(alice()).param("reason", "x")).andExpect(status().isForbidden());
        mvc.perform(post("/tenants").with(alice()).param("id", slug())).andExpect(status().isForbidden());

        assertThat(store.get(id).status()).isEqualTo(TenantStatus.ACTIVE);
    }

    @Test
    @DisplayName("a name with markup is shown as text, in the list, the detail and the form")
    void valuesAreHtmlEscaped() throws Exception {
        String id = slug();
        NewTenantRequest asked = new NewTenantRequest(id, "<script>alert(1)</script>", List.of("realm"), List.of(), null, null, null,
                null, new Tenant.FirstAdmin("admin", "admin@" + id + ".example.org"), null);
        change.create(asked.toTenant(settings, clock), "setup");
        setStep(id, "provision", "identity", "failed", "<img src=x onerror=alert(2)>");

        for (String body : List.of(page("/tenants"), page("/tenants/" + id))) {
            assertThat(body).doesNotContain("<script>alert(1)").doesNotContain("<img src=x").contains("&lt;script&gt;alert(1)");
        }
        String form = mvc.perform(post("/tenants").with(alice()).with(csrf()).param("id", "x<b>").param("name", "<script>alert(3)</script>"))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(form).doesNotContain("<script>alert(3)").contains("&lt;script&gt;alert(3)");
    }

    @Test
    @DisplayName("the exports are the answers to the current export command only, on the page and in the API")
    void exportsListOnlyTheCurrentCommandsAnswers() throws Exception {
        String id = activeTenant();
        change.offboard(id, "setup");
        UUID earlier = UUID.randomUUID();
        UUID current = UUID.randomUUID();
        UUID removeAudit = UUID.randomUUID();
        Instant at = Instant.now();
        results.recordCommand(earlier, id, "export", at);
        results.recordCommand(current, id, "export", at);
        results.recordCommand(removeAudit, id, "remove-audit", at);
        results.upsert(new CommandResult(earlier, id, "export", "appointment", "clinic", "failed", null, null, null, "disk full", at));
        results.upsert(new CommandResult(earlier, id, "export", "audit", "audit", "succeeded", "file:/old/audit-audit.zip",
                "e".repeat(64), 11L, null, at));
        results.upsert(new CommandResult(current, id, "export", "appointment", "clinic", "succeeded", "file:/new/appointment-clinic.zip",
                "a".repeat(64), 2048L, null, at));
        results.upsert(new CommandResult(current, id, "export", "audit", "audit", "succeeded", "file:/new/audit-audit.zip",
                "b".repeat(64), 4096L, null, at));
        results.upsert(new CommandResult(removeAudit, id, "remove-audit", "audit", "audit", "succeeded", null, null, null, null, at));
        jdbc.sql("UPDATE registry.tenant_step SET state = 'done', detail = CAST(:detail AS jsonb) WHERE tenant_id = :id"
                + " AND process = 'offboard' AND step = 'export'")
                .param("detail", "{\"commandId\":\"" + current + "\",\"attempt\":2,\"sentAt\":\"" + at + "\"}").param("id", id).update();

        String body = page("/tenants/" + id);
        assertThat(body).contains("file:/new/appointment-clinic.zip").contains("file:/new/audit-audit.zip").contains("a".repeat(64))
                .contains("2048").doesNotContain("file:/old/").doesNotContain("disk full").doesNotContain("e".repeat(64));

        mvc.perform(get("/api/tenants/" + id).with(admin("alice"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.exports.length()").value(2))
                .andExpect(jsonPath("$.data.exports[?(@.location=='file:/new/audit-audit.zip')].bytes").value(4096))
                .andExpect(jsonPath("$.data.exports[?(@.location=='file:/old/audit-audit.zip')]").isEmpty());
    }

    @Test
    @DisplayName("before the export command is sent, no answer is listed as an export")
    void noExportsBeforeTheCommand() throws Exception {
        String id = activeTenant();
        change.offboard(id, "setup");
        UUID stray = UUID.randomUUID();
        results.recordCommand(stray, id, "export", Instant.now());
        results.upsert(new CommandResult(stray, id, "export", "audit", "audit", "succeeded", "file:/stray.zip",
                "c".repeat(64), 1L, null, Instant.now()));

        assertThat(page("/tenants/" + id)).doesNotContain("file:/stray.zip");
        mvc.perform(get("/api/tenants/" + id).with(admin("alice"))).andExpect(jsonPath("$.data.exports").isEmpty())
                .andExpect(content().string(not(containsString("stray"))));
    }
}
