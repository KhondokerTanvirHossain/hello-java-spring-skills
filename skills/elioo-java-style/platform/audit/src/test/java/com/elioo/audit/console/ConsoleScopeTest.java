package com.elioo.audit.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUserAuthority;

import com.elioo.audit.store.KnownTenants;

/** Whose rows a signed-in user may read (R8). */
@DisplayName("ConsoleScope")
class ConsoleScopeTest {

    private static OidcUser user(String role, Map<String, Object> extraClaims) {
        java.util.Map<String, Object> claims = new java.util.HashMap<>(extraClaims);
        claims.put("sub", "auditor-1");
        OidcIdToken token = new OidcIdToken("token", Instant.now(), Instant.now().plusSeconds(300), claims);
        return new DefaultOidcUser(List.of(new SimpleGrantedAuthority(role)), token);
    }

    /**
     * What Spring Security's OIDC login gives: the principal carries the ID token and only its {@code OidcUserAuthority}
     * (and scopes); the realm roles are on the token's authorities, put there by {@link RealmRolesMapper}.
     */
    private static Authentication auth(String role, Map<String, Object> extraClaims) {
        OidcUser principal = user("OIDC_USER", extraClaims);
        return new OAuth2AuthenticationToken(principal, List.of(new SimpleGrantedAuthority(role)), "keycloak");
    }

    private static Authentication mapped(Map<String, Object> claims) {
        Map<String, Object> all = new java.util.HashMap<>(claims);
        all.put("sub", "auditor-1");
        OidcIdToken token = new OidcIdToken("token", Instant.now(), Instant.now().plusSeconds(300), all);
        OidcUserAuthority authority = new OidcUserAuthority(token, null);
        OidcUser principal = new DefaultOidcUser(List.of(authority), token);
        return new OAuth2AuthenticationToken(principal, new RealmRolesMapper().mapAuthorities(List.of(authority)),
                "keycloak");
    }

    @Test
    @DisplayName("the platform-auditor role that RealmRolesMapper puts on the token (not on the principal) makes a platform scope")
    void platformAuditorFromMappedRealmRoles() {
        Map<String, Object> realmAccess = Map.of("roles", List.of("platform-auditor"));

        assertThat(ConsoleScope.of(mapped(Map.of("realm_access", realmAccess)), true))
                .isEqualTo(new ConsoleScope(null, true));
        assertThat(ConsoleScope.of(mapped(Map.of("realm_access", Map.of("roles", List.of("auditor")))), true))
                .isEqualTo(new ConsoleScope("-", false));
        assertThat(ConsoleScope.of(mapped(Map.of("realm_access", realmAccess, "tenant_id", "acme")), true))
                .isEqualTo(new ConsoleScope("acme", false));
    }

    @Test
    @DisplayName("tenancy off: every row, whoever signs in, and no tenant is asked")
    void tenancyOffSeesEverything() {
        ConsoleScope scope = ConsoleScope.of(auth("ROLE_AUDITOR", Map.of("tenant_id", "acme")), false);

        assertThat(scope).isEqualTo(new ConsoleScope(null, true));
    }

    @Test
    @DisplayName("a tenant_id claim is the tenant, and not the platform")
    void tenantClaimIsTheTenant() {
        ConsoleScope scope = ConsoleScope.of(auth("ROLE_AUDITOR", Map.of("tenant_id", "acme")), true);

        assertThat(scope).isEqualTo(new ConsoleScope("acme", false));
        assertThat(scope.effectiveTenant(null)).isEqualTo("acme");
        assertThat(scope.effectiveTenant("acme")).isEqualTo("acme");
    }

    @Test
    @DisplayName("a tenant_id claim wins over the platform-auditor role: a tenant realm's user is never platform-wide")
    void tenantClaimWinsOverPlatformRole() {
        assertThat(ConsoleScope.of(auth("ROLE_PLATFORM-AUDITOR", Map.of("tenant_id", "acme")), true))
                .isEqualTo(new ConsoleScope("acme", false));
    }

    @Test
    @DisplayName("the platform-auditor is platform-wide and must pick a tenant, or - for rows with no tenant")
    void platformAuditorPicksOne() {
        ConsoleScope scope = ConsoleScope.of(auth("ROLE_PLATFORM-AUDITOR", Map.of()), true);

        assertThat(scope).isEqualTo(new ConsoleScope(null, true));
        assertThat(scope.effectiveTenant("acme")).isEqualTo("acme");
        assertThat(scope.effectiveTenant("-")).isEqualTo("-");
        assertThatThrownBy(() -> scope.effectiveTenant(null)).isInstanceOf(InvalidSearchException.class)
                .hasMessageContaining("tenant");
        assertThatThrownBy(() -> scope.effectiveTenant("  ")).isInstanceOf(InvalidSearchException.class);
        assertThatThrownBy(() -> scope.effectiveTenant("Not A Slug")).isInstanceOf(InvalidSearchException.class);
    }

    @Test
    @DisplayName("the platform-auditor's pick must be a tenant the service knows; - and a tenant user's own are not asked,"
            + " and with tenancy off nothing is")
    void platformAuditorsPickMustBeKnown() {
        Authentication platform = auth("ROLE_PLATFORM-AUDITOR", Map.of());
        Authentication tenantUser = auth("ROLE_AUDITOR", Map.of("tenant_id", "acme"));
        KnownTenants onlyAcme = "acme"::equals;
        KnownTenants none = slug -> {
            throw new AssertionError("not asked: " + slug);
        };

        assertThat(ConsoleScope.tenantFor(platform, true, "acme", onlyAcme)).isEqualTo("acme");
        assertThatThrownBy(() -> ConsoleScope.tenantFor(platform, true, "acme-typo", onlyAcme))
                .isInstanceOf(InvalidSearchException.class).hasMessage("Invalid fields: tenant");
        assertThat(ConsoleScope.tenantFor(platform, true, "-", none)).isEqualTo("-");
        assertThat(ConsoleScope.tenantFor(tenantUser, true, null, none)).isEqualTo("acme");
        assertThat(ConsoleScope.tenantFor(platform, false, "acme-typo", none)).isNull();
    }

    @Test
    @DisplayName("an auditor without a tenant_id sees the rows with no tenant only")
    void auditorWithoutClaimSeesUntenantedRows() {
        ConsoleScope scope = ConsoleScope.of(auth("ROLE_AUDITOR", Map.of()), true);

        assertThat(scope).isEqualTo(new ConsoleScope("-", false));
        assertThat(scope.effectiveTenant(null)).isEqualTo("-");
        assertThat(scope.effectiveTenant("-")).isEqualTo("-");
    }

    @Test
    @DisplayName("a tenant_id claim that is present but no tenant slug (blank, a list, a number, \"-\", upper case) is denied")
    void unusableClaimIsDenied() {
        for (Object claim : List.of(" ", "", List.of("acme", "beta"), 7, "-", "Acme", "a", "acme beta")) {
            assertThatThrownBy(() -> ConsoleScope.of(auth("ROLE_AUDITOR", Map.of("tenant_id", claim)), true))
                    .as(String.valueOf(claim)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> ConsoleScope.of(auth("ROLE_PLATFORM-AUDITOR", Map.of("tenant_id", claim)), true))
                    .as(String.valueOf(claim)).isInstanceOf(AccessDeniedException.class);
        }
        assertThat(ConsoleScope.of(auth("ROLE_AUDITOR", Map.of("tenant_id", " ")), false))
                .isEqualTo(new ConsoleScope(null, true));
    }

    @Test
    @DisplayName("an auditor asking for another tenant is denied, whichever the way of asking")
    void auditorAskingForAnotherTenantIsDenied() {
        ConsoleScope tenant = ConsoleScope.of(auth("ROLE_AUDITOR", Map.of("tenant_id", "acme")), true);
        ConsoleScope untenanted = ConsoleScope.of(auth("ROLE_AUDITOR", Map.of()), true);

        assertThatThrownBy(() -> tenant.effectiveTenant("beta")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> tenant.effectiveTenant("-")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> tenant.effectiveTenant("")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> untenanted.effectiveTenant("acme")).isInstanceOf(AccessDeniedException.class);
    }
}
