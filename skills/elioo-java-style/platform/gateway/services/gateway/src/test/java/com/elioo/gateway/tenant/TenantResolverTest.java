package com.elioo.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.elioo.gateway.auth.TokenClaims;
import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;
import com.elioo.gateway.core.validation.ErrorCode;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class TenantResolverTest {

    private static final String SHARED = "http://auth.localhost:58081/realms/shared";
    private static final String ACME_REALM = "http://auth.localhost:58081/realms/t-acme";
    private static final KeycloakEndpoints ENDPOINTS =
            KeycloakEndpoints.of(URI.create(SHARED), URI.create("http://keycloak:8080"));

    private static final RouteGroup REALM_GROUP =
            new RouteGroup("staff", TenantMode.REALM, false, true, List.of(), List.of("/api/**"));
    private static final RouteGroup ORG_GROUP =
            new RouteGroup("orgs", TenantMode.ORGANIZATION, false, true, List.of(), List.of("/org/**"));
    private static final RouteGroup CLIENT_GROUP =
            new RouteGroup("partner", TenantMode.API_CLIENT, false, false, List.of(), List.of("/partner/**"));

    private final TenantDirectory directory = new TenantDirectory(new SimpleMeterRegistry());
    private final TenantResolver resolver = new TenantResolver(directory, "shared", ENDPOINTS);

    private void put(String id, String status, List<String> modes, String realm, String org, List<String> clients) {
        String json = "{\"id\":\"" + id + "\",\"status\":\"" + status + "\",\"modes\":" + array(modes)
                + ",\"identity\":{\"realm\":" + quote(realm) + ",\"organizationId\":" + quote(org)
                + ",\"clientIds\":" + array(clients) + "},\"hosts\":[],\"updatedAt\":\"2026-12-08T09:30:00Z\"}";
        directory.apply(id, json.getBytes(StandardCharsets.UTF_8));
    }

    private static String quote(String s) {
        return s == null ? "null" : "\"" + s + "\"";
    }

    private static String array(List<String> items) {
        return items.stream().map(TenantResolverTest::quote).collect(Collectors.joining(",", "[", "]"));
    }

    private void acme(String status) {
        put("acme", status, List.of("realm", "organization", "api-client"), "t-acme", "org-1", List.of("c-1"));
        directory.markCaughtUp();
    }

    private static TokenClaims realmToken() {
        return new TokenClaims(ACME_REALM, "web", "acme", "realm", Set.of());
    }

    private static TokenClaims orgToken(Set<String> organizations) {
        return new TokenClaims(SHARED, "web", "acme", "organization", organizations);
    }

    private static TokenClaims clientToken(String issuer, String client) {
        return new TokenClaims(issuer, client, "acme", "api-client", Set.of());
    }

    private TenantDecision.Refuse refused(RouteGroup group, TokenClaims claims, Optional<TenantRecord> host,
            ErrorCode code, Duration retry, String reason) {
        TenantDecision decision = resolver.resolve(group, claims, host);
        assertThat(decision).isInstanceOf(TenantDecision.Refuse.class);
        TenantDecision.Refuse refuse = (TenantDecision.Refuse) decision;
        assertThat(refuse.code()).isEqualTo(code);
        assertThat(refuse.retryAfter()).isEqualTo(retry);
        assertThat(refuse.reason()).isEqualTo(reason);
        return refuse;
    }

    private void refused(RouteGroup group, TokenClaims claims, ErrorCode code, Duration retry, String reason) {
        refused(group, claims, Optional.empty(), code, retry, reason);
    }

    @Test
    void notReadyIs503() {
        put("acme", "active", List.of("realm"), "t-acme", null, List.of());

        refused(REALM_GROUP, realmToken(), ErrorCode.TENANT_NOT_READY, Duration.ofSeconds(5), "not-ready");
    }

    @Test
    void noModeIs401() {
        acme("active");
        refused(REALM_GROUP, new TokenClaims(ACME_REALM, "web", "acme", null, Set.of()),
                ErrorCode.AUTH_REQUIRED, null, "no-mode");
        refused(REALM_GROUP, new TokenClaims(ACME_REALM, "web", "acme", "Realm", Set.of()),
                ErrorCode.AUTH_REQUIRED, null, "no-mode");
    }

    @Test
    void noTenantIs401() {
        acme("active");
        refused(REALM_GROUP, new TokenClaims(ACME_REALM, "web", null, "realm", Set.of()),
                ErrorCode.AUTH_REQUIRED, null, "no-tenant");
        refused(REALM_GROUP, new TokenClaims(ACME_REALM, "web", "Not A Slug", "realm", Set.of()),
                ErrorCode.AUTH_REQUIRED, null, "no-tenant");
    }

    @Test
    void unknownTenantIs401() {
        acme("active");
        refused(REALM_GROUP, new TokenClaims("http://auth.localhost:58081/realms/t-other", "web", "acme", "realm",
                Set.of()), ErrorCode.AUTH_REQUIRED, null, "unknown-tenant");
        refused(REALM_GROUP, new TokenClaims("https://elsewhere/realms/t-acme", "web", "acme", "realm", Set.of()),
                ErrorCode.AUTH_REQUIRED, null, "unknown-tenant");
        refused(REALM_GROUP, new TokenClaims(null, "web", "acme", "realm", Set.of()),
                ErrorCode.AUTH_REQUIRED, null, "unknown-tenant");
    }

    @Test
    void tenantMismatchIs401() {
        acme("active");
        refused(REALM_GROUP, new TokenClaims(ACME_REALM, "web", "beta", "realm", Set.of()),
                ErrorCode.AUTH_REQUIRED, null, "tenant-mismatch");
    }

    @Test
    void removedIs401() {
        acme("removed");
        refused(REALM_GROUP, realmToken(), ErrorCode.AUTH_REQUIRED, null, "removed");
    }

    @Test
    void provisioningIs503() {
        acme("provisioning");
        refused(REALM_GROUP, realmToken(), ErrorCode.TENANT_NOT_READY, Duration.ofSeconds(5), "provisioning");
    }

    @Test
    void suspendedIs403() {
        acme("suspended");
        refused(REALM_GROUP, realmToken(), ErrorCode.TENANT_SUSPENDED, null, "suspended");
    }

    @Test
    void hostMismatchIs401() {
        acme("active");
        put("beta", "active", List.of("realm"), "t-beta", null, List.of());
        refused(REALM_GROUP, realmToken(), directory.bySlug("beta"), ErrorCode.AUTH_REQUIRED, null,
                "host-mismatch");
    }

    @Test
    void modeMismatchIs403() {
        acme("active");
        refused(ORG_GROUP, realmToken(), ErrorCode.TENANT_MODE_MISMATCH, null, "mode");
    }

    @Test
    void realmTenantPasses() {
        acme("active");

        TenantDecision decision = resolver.resolve(REALM_GROUP, realmToken(), directory.bySlug("acme"));

        assertThat(decision).isEqualTo(new TenantDecision.Pass(directory.bySlug("acme").orElseThrow(), false));
    }

    @Test
    void organizationTenantPasses() {
        acme("active");

        TenantDecision decision = resolver.resolve(ORG_GROUP, orgToken(Set.of("org-1")), Optional.empty());

        assertThat(decision).isEqualTo(new TenantDecision.Pass(directory.bySlug("acme").orElseThrow(), false));
    }

    @Test
    void sharedRealmClientPasses() {
        acme("active");

        TenantDecision decision = resolver.resolve(CLIENT_GROUP, clientToken(SHARED, "c-1"), Optional.empty());

        assertThat(decision).isEqualTo(new TenantDecision.Pass(directory.bySlug("acme").orElseThrow(), true));
    }

    @Test
    void tenantRealmClientPasses() {
        acme("active");

        TenantDecision decision = resolver.resolve(CLIENT_GROUP, clientToken(ACME_REALM, "c-1"), Optional.empty());

        assertThat(decision).isEqualTo(new TenantDecision.Pass(directory.bySlug("acme").orElseThrow(), true));
    }

    @Test
    void tenantRealmClientNotListedIsUnknown() {
        acme("active");
        refused(CLIENT_GROUP, clientToken(ACME_REALM, "c-9"), ErrorCode.AUTH_REQUIRED, null, "unknown-tenant");
    }

    @Test
    void twoOrganizationsIsUnknownTenant() {
        acme("active");
        refused(ORG_GROUP, orgToken(Set.of("org-1", "org-2")), ErrorCode.AUTH_REQUIRED, null, "unknown-tenant");
        refused(ORG_GROUP, orgToken(Set.of()), ErrorCode.AUTH_REQUIRED, null, "unknown-tenant");
    }

    @Test
    void organizationTokenFromTenantRealmIsUnknown() {
        acme("active");
        refused(ORG_GROUP, new TokenClaims(ACME_REALM, "web", "acme", "organization", Set.of("org-1")),
                ErrorCode.AUTH_REQUIRED, null, "unknown-tenant");
    }

    @Test
    void userTokenOnApiClientGroupIsModeMismatch() {
        acme("active");
        refused(CLIENT_GROUP, realmToken(), ErrorCode.TENANT_MODE_MISMATCH, null, "mode");
    }

    @Test
    void clientTokenOnRealmGroupIsModeMismatch() {
        acme("active");
        refused(REALM_GROUP, clientToken(SHARED, "c-1"), ErrorCode.TENANT_MODE_MISMATCH, null, "mode");
    }

    @Test
    void groupModeNotInTenantModesIsModeMismatch() {
        put("acme", "active", List.of("realm"), "t-acme", null, List.of("c-1"));
        directory.markCaughtUp();
        refused(CLIENT_GROUP, clientToken(ACME_REALM, "c-1"), ErrorCode.TENANT_MODE_MISMATCH, null, "mode");
    }

    @Test
    void suspendedBeatsModeMismatch() {
        acme("suspended");
        refused(CLIENT_GROUP, realmToken(), ErrorCode.TENANT_SUSPENDED, null, "suspended");
    }

    @Test
    void offboardingIsSuspended() {
        acme("offboarding");
        refused(REALM_GROUP, realmToken(), ErrorCode.TENANT_SUSPENDED, null, "suspended");
    }

    @Test
    void platformGroupIsAProgrammingError() {
        acme("active");
        RouteGroup platform = new RouteGroup("platform", TenantMode.REALM, true, false, List.of(), List.of("/p/**"));

        assertThatThrownBy(() -> resolver.resolve(platform, realmToken(), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void removedRealmOnlyTenantWithOrganizationTokenIsUnknown() {
        put("acme", "removed", List.of("realm"), "t-acme", null, List.of());
        directory.markCaughtUp();

        refused(ORG_GROUP, orgToken(Set.of("org-1")), ErrorCode.AUTH_REQUIRED, null, "unknown-tenant");
    }

    @Test
    void sharedRealmTokenIsNeverRealmMode() {
        put("acme", "active", List.of("realm"), "shared", null, List.of());
        directory.markCaughtUp();

        refused(REALM_GROUP, new TokenClaims(SHARED, "web", "acme", "realm", Set.of()),
                ErrorCode.AUTH_REQUIRED, null, "unknown-tenant");
    }

    @Test
    void sharedRealmClientTokenIgnoresARecordClaimingTheSharedRealm() {
        // acme claims the shared realm and lists api-acme; beta lists it too, so byClient is a conflict.
        put("acme", "active", List.of("api-client"), "shared", null, List.of("api-acme"));
        put("beta", "active", List.of("api-client"), "t-beta", null, List.of("api-acme"));
        directory.markCaughtUp();

        refused(CLIENT_GROUP, clientToken(SHARED, "api-acme"), ErrorCode.AUTH_REQUIRED, null, "unknown-tenant");
    }

    @Test
    void sharedRealmClientTokenResolvesByClientNotByTheClaimedRealm() {
        // acme claims the shared realm and lists no client; beta owns api-x. Through the realm branch acme would be
        // found and then fail its client list (unknown-tenant); through byClient the client is beta's.
        put("acme", "active", List.of("api-client"), "shared", null, List.of());
        put("beta", "active", List.of("api-client"), "t-beta", null, List.of("api-x"));
        directory.markCaughtUp();

        refused(CLIENT_GROUP, clientToken(SHARED, "api-x"), ErrorCode.AUTH_REQUIRED, null, "tenant-mismatch");
    }

    @Test
    void removedRecordClaimingTheSharedRealmIsUnknownToARealmModeSharedToken() {
        put("acme", "removed", List.of("realm"), "shared", null, List.of());
        directory.markCaughtUp();

        refused(REALM_GROUP, new TokenClaims(SHARED, "web", "acme", "realm", Set.of()),
                ErrorCode.AUTH_REQUIRED, null, "unknown-tenant");
    }
}
