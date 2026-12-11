package com.elioo.tenants.tenant;

import static com.elioo.tenants.tenant.TestSettings.CLOCK;
import static com.elioo.tenants.tenant.TestSettings.settings;
import static com.elioo.tenants.tenant.TestSettings.valid;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.core.validation.ErrorCode;

@DisplayName("NewTenantRequest")
class NewTenantRequestTest {

    private static NewTenantRequest with(String id, String name, List<String> modes, List<String> hosts,
            Map<String, String> placements, String plan, NewTenantRequest.Offboarding offboarding, Integer rps,
            Tenant.FirstAdmin admin, Tenant.ApiClient apiClient) {
        return new NewTenantRequest(id, name, modes, hosts, placements, plan, offboarding, rps, admin, apiClient);
    }

    private static NewTenantRequest withId(String id) {
        NewTenantRequest v = valid();
        return with(id, v.name(), v.modes(), v.hosts(), v.placements(), v.plan(), v.offboarding(),
                v.requestsPerSecond(), v.firstAdmin(), v.apiClient());
    }

    private static NewTenantRequest withName(String name) {
        NewTenantRequest v = valid();
        return with(v.id(), name, v.modes(), v.hosts(), v.placements(), v.plan(), v.offboarding(),
                v.requestsPerSecond(), v.firstAdmin(), v.apiClient());
    }

    private static NewTenantRequest withModes(List<String> modes) {
        NewTenantRequest v = valid();
        return with(v.id(), v.name(), modes, v.hosts(), v.placements(), v.plan(), v.offboarding(),
                v.requestsPerSecond(), v.firstAdmin(), v.apiClient());
    }

    private static NewTenantRequest withHosts(List<String> hosts) {
        NewTenantRequest v = valid();
        return with(v.id(), v.name(), v.modes(), hosts, v.placements(), v.plan(), v.offboarding(),
                v.requestsPerSecond(), v.firstAdmin(), v.apiClient());
    }

    private static NewTenantRequest withPlacements(Map<String, String> placements) {
        NewTenantRequest v = valid();
        return with(v.id(), v.name(), v.modes(), v.hosts(), placements, v.plan(), v.offboarding(),
                v.requestsPerSecond(), v.firstAdmin(), v.apiClient());
    }

    private static NewTenantRequest withAdmin(Tenant.FirstAdmin admin) {
        NewTenantRequest v = valid();
        return with(v.id(), v.name(), v.modes(), v.hosts(), v.placements(), v.plan(), v.offboarding(),
                v.requestsPerSecond(), admin, v.apiClient());
    }

    private static NewTenantRequest withApiClient(List<String> modes, Tenant.FirstAdmin admin, Tenant.ApiClient client) {
        NewTenantRequest v = valid();
        return with(v.id(), v.name(), modes, v.hosts(), v.placements(), v.plan(), v.offboarding(),
                v.requestsPerSecond(), admin, client);
    }

    private static NewTenantRequest withOffboarding(NewTenantRequest.Offboarding offboarding) {
        NewTenantRequest v = valid();
        return with(v.id(), v.name(), v.modes(), v.hosts(), v.placements(), v.plan(), offboarding,
                v.requestsPerSecond(), v.firstAdmin(), v.apiClient());
    }

    private static NewTenantRequest withRate(Integer rps) {
        NewTenantRequest v = valid();
        return with(v.id(), v.name(), v.modes(), v.hosts(), v.placements(), v.plan(), v.offboarding(), rps,
                v.firstAdmin(), v.apiClient());
    }

    private static List<String> violations(NewTenantRequest request) {
        return request.violations(settings());
    }

    @Test
    @DisplayName("a valid request has no violation")
    void validRequestPasses() {
        assertThat(violations(valid())).isEmpty();
    }

    @Test
    @DisplayName("the id must be a slug")
    void idMustBeASlug() {
        for (String bad : new String[] {null, "", "a", "Acme", "a--b", "acme-", "1acme"}) {
            assertThat(violations(withId(bad))).as("id " + bad).contains("id: must be a slug (a-z, 0-9, single hyphens, 2 to 31 characters, starting with a letter)");
        }
    }

    @Test
    @DisplayName("the name is 1 to 200 characters")
    void nameLength() {
        assertThat(violations(withName("x"))).isEmpty();
        assertThat(violations(withName("x".repeat(200)))).isEmpty();
        assertThat(violations(withName(null))).containsExactly("name: must be 1 to 200 characters");
        assertThat(violations(withName(""))).containsExactly("name: must be 1 to 200 characters");
        assertThat(violations(withName("x".repeat(201)))).containsExactly("name: must be 1 to 200 characters");
    }

    @Test
    @DisplayName("modes are not empty, distinct and known")
    void modesRules() {
        assertThat(violations(withModes(null))).contains("modes: at least one is required");
        assertThat(violations(withModes(List.of()))).contains("modes: at least one is required");
        assertThat(violations(withModes(List.of("realm", "realm")))).contains("modes: must be distinct");
        assertThat(violations(withModes(List.of("teleport")))).contains("modes: one is not a known mode");
    }

    @Test
    @DisplayName("realm and organization together are refused: a person belongs to one identity (R9)")
    void realmAndOrganizationTogetherRefused() {
        assertThat(violations(withModes(List.of("realm", "organization"))))
                .contains("modes: realm and organization exclude each other");
        assertThat(violations(withApiClient(List.of("realm", "api-client"), valid().firstAdmin(), null))).isEmpty();
        assertThat(violations(withApiClient(List.of("organization", "api-client"), valid().firstAdmin(), null))).isEmpty();
    }

    @Test
    @DisplayName("hosts are lower-case RFC 1123 names of at most 253 characters, and only with realm")
    void hostRules() {
        assertThat(violations(withHosts(List.of("acme.example.test", "portal.acme.example.test")))).isEmpty();
        assertThat(violations(withHosts(List.of("-bad.example.test")))).contains("hosts: one is not a valid host name");
        assertThat(violations(withHosts(List.of("bad_host.example.test")))).contains("hosts: one is not a valid host name");
        assertThat(violations(withHosts(List.of("a..b.example.test")))).contains("hosts: one is not a valid host name");
        assertThat(violations(withHosts(List.of("a".repeat(64) + ".example.test")))).contains("hosts: one is not a valid host name");
        String tooLong = ("a".repeat(60) + ".").repeat(5) + "test";
        assertThat(tooLong.length()).isGreaterThan(253);
        assertThat(violations(withHosts(List.of(tooLong)))).contains("hosts: at most 253 characters each");
        assertThat(violations(withHosts(List.of("same.example.test", "same.example.test")))).contains("hosts: must be distinct");

        NewTenantRequest organization = withApiClient(List.of("organization"), valid().firstAdmin(), null);
        NewTenantRequest withHost = new NewTenantRequest(organization.id(), organization.name(), organization.modes(),
                List.of("acme.example.test"), null, null, null, null, organization.firstAdmin(), null);
        assertThat(violations(withHost)).contains("hosts: only with the realm mode");
    }

    @Test
    @DisplayName("a host is lower-cased and loses one trailing dot before it is checked or stored")
    void hostsAreNormalizedFirst() {
        NewTenantRequest request = withHosts(List.of("Portal.Acme.Example.Test."));
        assertThat(violations(request)).isEmpty();
        assertThat(request.toTenant(settings(), CLOCK).hosts()).containsExactly("acme.example.org", "portal.acme.example.test");
        assertThat(violations(withHosts(List.of("portal.example.test..")))).contains("hosts: one is not a valid host name");
    }

    @Test
    @DisplayName("the default host <id>.<baseDomain> is always first and is not listed twice")
    void defaultHostComesFirst() {
        assertThat(valid().toTenant(settings(), CLOCK).hosts()).containsExactly("acme.example.org");
        assertThat(withHosts(List.of("z.example.test", "a.example.test")).toTenant(settings(), CLOCK).hosts())
                .containsExactly("acme.example.org", "z.example.test", "a.example.test");
        assertThat(violations(withHosts(List.of("ACME.example.org")))).isEmpty();
        assertThat(withHosts(List.of("ACME.example.org")).toTenant(settings(), CLOCK).hosts())
                .containsExactly("acme.example.org");
    }

    @Test
    @DisplayName("placements name known contexts and known databases, and a missing context takes its default")
    void placementRules() {
        assertThat(violations(withPlacements(Map.of("nowhere", "main")))).contains("placements: one is not a known context");
        assertThat(violations(withPlacements(Map.of("clinic", "nowhere")))).contains("placements: one is not a known database");
        Tenant tenant = valid().toTenant(settings(), CLOCK);
        assertThat(tenant.placements()).containsOnlyKeys("clinic", "billing");
        assertThat(tenant.placements().get("clinic")).isEqualTo(new Placement("main", "t_acme"));
        assertThat(tenant.placements().get("billing")).isEqualTo(new Placement("ledger", "t_acme"));
        Tenant moved = withPlacements(Map.of("clinic", "ledger", "billing", "main")).toTenant(settings(), CLOCK);
        assertThat(moved.placements().get("clinic")).isEqualTo(new Placement("ledger", "t_acme"));
    }

    @Test
    @DisplayName("two contexts of one tenant on one database are refused (R11)")
    void twoContextsOnOneDatabaseRefused() {
        assertThat(violations(withPlacements(Map.of("billing", "main"))))
                .contains("placements: two contexts share one database");
        assertThat(violations(withPlacements(Map.of("clinic", "ledger"))))
                .contains("placements: two contexts share one database");
    }

    @Test
    @DisplayName("a first admin is required with realm or organization, refused without, and well formed")
    void firstAdminRules() {
        assertThat(violations(withAdmin(null))).contains("firstAdmin: required with the realm or organization mode");
        assertThat(violations(withApiClient(List.of("api-client"), valid().firstAdmin(), null)))
                .contains("firstAdmin: only with the realm or organization mode");
        assertThat(violations(withApiClient(List.of("api-client"), null, null))).isEmpty();
        assertThat(violations(withAdmin(new Tenant.FirstAdmin("ab", "a@b.example")))).contains("firstAdmin.username: must match ^[a-z0-9._@-]{3,100}$");
        assertThat(violations(withAdmin(new Tenant.FirstAdmin("Admin", "a@b.example")))).contains("firstAdmin.username: must match ^[a-z0-9._@-]{3,100}$");
        assertThat(violations(withAdmin(new Tenant.FirstAdmin("admin", "not-an-address")))).contains("firstAdmin.email: must be an email address");
        assertThat(violations(withAdmin(new Tenant.FirstAdmin("admin", null)))).contains("firstAdmin.email: must be an email address");
    }

    @Test
    @DisplayName("an API client is only with api-client, defaults to client-secret, and private-key-jwt needs an https JWKS URL")
    void apiClientRules() {
        assertThat(violations(withApiClient(List.of("realm"), valid().firstAdmin(), new Tenant.ApiClient("client-secret", null))))
                .contains("apiClient: only with the api-client mode");
        NewTenantRequest plain = withApiClient(List.of("api-client"), null, null);
        assertThat(plain.toTenant(settings(), CLOCK).apiClient()).isEqualTo(new Tenant.ApiClient("client-secret", null));
        assertThat(violations(withApiClient(List.of("api-client"), null, new Tenant.ApiClient("private-key-jwt", null))))
                .contains("apiClient.jwksUrl: an https URL is required with private-key-jwt");
        assertThat(violations(withApiClient(List.of("api-client"), null, new Tenant.ApiClient("private-key-jwt", "http://keys.example.test/jwks"))))
                .contains("apiClient.jwksUrl: an https URL is required with private-key-jwt");
        assertThat(violations(withApiClient(List.of("api-client"), null, new Tenant.ApiClient("private-key-jwt", "https://keys.example.test/jwks")))).isEmpty();
        assertThat(violations(withApiClient(List.of("api-client"), null, new Tenant.ApiClient("magic", null))))
                .contains("apiClient.auth: must be client-secret or private-key-jwt");
    }

    @Test
    @DisplayName("an audit retention over 100 years is a violation of offboarding.auditRetention, never a 500")
    void auditRetentionOver100YearsIsAViolation() {
        assertThat(violations(withOffboarding(new NewTenantRequest.Offboarding(null, null, null, "P100Y")))).isEmpty();
        for (String tooLong : new String[] {"P101Y", "P999999999Y", "P1201M"}) {
            assertThat(violations(withOffboarding(new NewTenantRequest.Offboarding(null, null, null, tooLong))))
                    .as(tooLong).containsExactly("offboarding.auditRetention: must be at most 100 years");
        }
    }

    @Test
    @DisplayName("offboarding days are 0 to 3650 and the audit retention is with-data or a period; absent means the defaults")
    void offboardingRules() {
        assertThat(valid().toTenant(settings(), CLOCK).offboarding()).isEqualTo(OffboardingPolicy.defaults());
        assertThat(violations(withOffboarding(new NewTenantRequest.Offboarding(false, 0, 3650, "P2Y")))).isEmpty();
        assertThat(violations(withOffboarding(new NewTenantRequest.Offboarding(null, -1, null, null))))
                .contains("offboarding.graceDays: must be 0 to 3650");
        assertThat(violations(withOffboarding(new NewTenantRequest.Offboarding(null, null, 3651, null))))
                .contains("offboarding.dataRetentionDays: must be 0 to 3650");
        for (String bad : new String[] {"forever", "P", "P1W", "2Y", "-P1Y", "P1Y2"}) {
            assertThat(violations(withOffboarding(new NewTenantRequest.Offboarding(null, null, null, bad))))
                    .as(bad).contains("offboarding.auditRetention: must be with-data or a period such as P2Y");
        }
        Tenant partial = withOffboarding(new NewTenantRequest.Offboarding(null, 30, null, "P2Y")).toTenant(settings(), CLOCK);
        assertThat(partial.offboarding()).isEqualTo(new OffboardingPolicy(true, 30, 0, AuditRetention.parse("P2Y")));
    }

    @Test
    @DisplayName("requests per second are 1 to 100000 and default to the registry's default")
    void rateRules() {
        assertThat(violations(withRate(1))).isEmpty();
        assertThat(violations(withRate(100000))).isEmpty();
        assertThat(violations(withRate(0))).containsExactly("requestsPerSecond: must be 1 to 100000");
        assertThat(violations(withRate(100001))).containsExactly("requestsPerSecond: must be 1 to 100000");
        assertThat(valid().toTenant(settings(), CLOCK).limits()).isEqualTo(new Limits(50));
        assertThat(withRate(7).toTenant(settings(), CLOCK).limits()).isEqualTo(new Limits(7));
    }

    @Test
    @DisplayName("a request that passes becomes a provisioning tenant at version 0")
    void toTenantStartsProvisioning() {
        Tenant tenant = valid().toTenant(settings(), CLOCK);
        assertThat(tenant.status()).isEqualTo(TenantStatus.PROVISIONING);
        assertThat(tenant.version()).isZero();
        assertThat(tenant.createdAt()).isEqualTo(Instant.parse("2026-12-08T10:00:00Z"));
        assertThat(tenant.updatedAt()).isEqualTo(tenant.createdAt());
        assertThat(tenant.identity()).isEqualTo(new Identity(null, null, List.of()));
        assertThat(tenant.modes()).containsExactly(TenantMode.REALM);
    }

    @Test
    @DisplayName("a request with a violation does not become a tenant")
    void toTenantRefusesAViolation() {
        assertThatThrownBy(() -> withId("Acme").toTenant(settings(), CLOCK))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID));
    }

    @Test
    @DisplayName("a violation names the field and the rule, never the value sent")
    void violationsNeverEchoValues() {
        NewTenantRequest request = new NewTenantRequest("Zq9-ID--", "n".repeat(250), List.of("realm", "realm", "zq9wormhole"),
                List.of("Zq9_Host.Example.Test"), Map.of("zq9context", "zq9db"), "p".repeat(300),
                new NewTenantRequest.Offboarding(null, 99999, 99999, "zq9-retention"), 987654,
                new Tenant.FirstAdmin("ZQ9-USER", "zq9-email"), new Tenant.ApiClient("zq9-auth", "http://zq9.example.test"));
        List<String> all = violations(request);
        assertThat(all).isNotEmpty();
        String joined = String.join("\n", all).toLowerCase();
        for (String value : new String[] {"zq9", "wormhole", "987654", "99999"}) {
            assertThat(joined).as(value).doesNotContain(value);
        }
        assertThat(all).allSatisfy(v -> assertThat(v).matches("^[A-Za-z.]+: .+"));
    }
}
