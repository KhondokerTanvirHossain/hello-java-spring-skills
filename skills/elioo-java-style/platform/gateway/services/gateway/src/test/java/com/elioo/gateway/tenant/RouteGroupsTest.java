package com.elioo.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.util.List;

import org.junit.jupiter.api.Test;

class RouteGroupsTest {

    private static final URI BASE = URI.create("https://app.example");

    private static RouteGroup group(String name, TenantMode mode, boolean platform, boolean tenantHosts,
            List<String> hosts, String... paths) {
        return new RouteGroup(name, mode, platform, tenantHosts, hosts, List.of(paths));
    }

    private static RouteGroup realm(String name, String... paths) {
        return group(name, TenantMode.REALM, false, true, List.of(), paths);
    }

    @Test
    void firstMatchWins() {
        RouteGroups groups = new RouteGroups(List.of(
                group("platform-admin", null, true, false, List.of("*"), "/api/*/analytics/analytics-admin/**"),
                realm("staff", "/api/**"),
                group("members", TenantMode.ORGANIZATION, false, false, List.of("*"), "/api/**")), BASE);

        assertThat(groups.match("acme.example", true, "/api/v1/analytics/analytics-admin/x").orElseThrow().name())
                .isEqualTo("platform-admin");
        assertThat(groups.match("acme.example", true, "/api/v1/appointment/patient/x").orElseThrow().name())
                .isEqualTo("staff");
        assertThat(groups.match("other.example", false, "/api/v1/appointment/patient/x").orElseThrow().name())
                .isEqualTo("members");
    }

    @Test
    void tenantHostsMatchOnlyTenantHosts() {
        RouteGroups groups = new RouteGroups(List.of(realm("staff", "/api/**")), BASE);

        assertThat(groups.match("acme.example", true, "/api/v1/a/b/c")).isPresent();
        assertThat(groups.match("acme.example", false, "/api/v1/a/b/c")).isEmpty();
    }

    @Test
    void starMatchesAnyHost() {
        RouteGroups groups = new RouteGroups(List.of(
                group("members", TenantMode.ORGANIZATION, false, false, List.of("*"), "/api/**")), BASE);

        assertThat(groups.match("whatever.example", false, "/api/v1/a/b/c")).isPresent();
        assertThat(groups.match("acme.example", true, "/api/v1/a/b/c")).isPresent();
    }

    @Test
    void namedHostMatchesWithoutRegardToCase() {
        RouteGroups groups = new RouteGroups(List.of(
                group("partner", TenantMode.API_CLIENT, false, false, List.of("Api.Example"),
                        "/api/*/appointment/doctor/**")), BASE);

        assertThat(groups.match("API.example", false, "/api/v1/appointment/doctor/x")).isPresent();
        assertThat(groups.match("api.example", false, "/api/v1/appointment/patient/x")).isEmpty();
        assertThat(groups.match("other.example", false, "/api/v1/appointment/doctor/x")).isEmpty();
    }

    @Test
    void pathPatternMustStartWithApi() {
        assertThatThrownBy(() -> new RouteGroups(List.of(realm("staff", "/other/**")), BASE))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("staff").hasMessageContaining("paths");
        assertThatThrownBy(() -> new RouteGroups(List.of(realm("staff", "/api")), BASE))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("staff");
    }

    @Test
    void duplicateNameRefused() {
        assertThatThrownBy(() -> new RouteGroups(List.of(realm("staff", "/api/**"), realm("staff", "/api/x/**")),
                BASE)).isInstanceOf(IllegalStateException.class).hasMessageContaining("staff")
                .hasMessageContaining("name");
    }

    @Test
    void nameIsLowerKebab() {
        assertThatThrownBy(() -> new RouteGroups(List.of(realm("Staff_1", "/api/**")), BASE))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Staff_1");
    }

    @Test
    void knownHostIncludesBaseUrlHost() {
        RouteGroups groups = new RouteGroups(List.of(
                group("partner", TenantMode.API_CLIENT, false, false, List.of("api.example"), "/api/**")), BASE);

        assertThat(groups.knownHost("app.example", false)).isTrue();
        assertThat(groups.knownHost("APP.example", false)).isTrue();
        assertThat(groups.knownHost("api.example", false)).isTrue();
        assertThat(groups.knownHost("acme.example", true)).isTrue();
        assertThat(groups.knownHost("evil.example", false)).isFalse();
        assertThat(groups.knownHost(null, false)).isFalse();
    }

    @Test
    void starMakesEveryHostKnown() {
        RouteGroups groups = new RouteGroups(List.of(
                group("members", TenantMode.ORGANIZATION, false, false, List.of("*"), "/api/**")), null);

        assertThat(groups.knownHost("anything.example", false)).isTrue();
    }

    @Test
    void platformGroupHasNoMode() {
        assertThat(new RouteGroups(List.of(group("admin", null, true, false, List.of("*"), "/api/**")), BASE)
                .match("x.example", false, "/api/v1/a/b/c").orElseThrow().platform()).isTrue();

        assertThatThrownBy(() -> new RouteGroups(
                List.of(group("admin", TenantMode.REALM, true, true, List.of(), "/api/**")), BASE))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("admin").hasMessageContaining("mode");
        assertThatThrownBy(() -> new RouteGroups(
                List.of(group("admin", null, false, true, List.of(), "/api/**")), BASE))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("admin").hasMessageContaining("mode");
    }

    @Test
    void aGroupNeedsTenantHostsOrHosts() {
        assertThatThrownBy(() -> new RouteGroups(
                List.of(group("staff", TenantMode.REALM, false, false, List.of(), "/api/**")), BASE))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("staff").hasMessageContaining("hosts");
    }

    @Test
    void anyModeTellsWhichModesAreInUse() {
        RouteGroups groups = new RouteGroups(List.of(realm("staff", "/api/**"),
                group("admin", null, true, false, List.of("*"), "/api/x/**")), BASE);

        assertThat(groups.anyMode(TenantMode.REALM)).isTrue();
        assertThat(groups.anyMode(TenantMode.API_CLIENT)).isFalse();
    }
}
