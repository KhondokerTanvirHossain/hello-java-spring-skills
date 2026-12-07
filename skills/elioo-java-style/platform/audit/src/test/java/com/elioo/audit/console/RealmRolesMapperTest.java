package com.elioo.audit.console;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.OidcUserAuthority;

@DisplayName("RealmRolesMapper")
class RealmRolesMapperTest {

    private final RealmRolesMapper mapper = new RealmRolesMapper();

    private static OidcUserAuthority authorityWith(String claim, Object value) {
        OidcIdToken token = OidcIdToken.withTokenValue("token").subject("user-1").claim(claim, value).build();
        return new OidcUserAuthority(token);
    }

    @Test
    @DisplayName("realm_access.roles of the ID token become ROLE_<UPPER> authorities")
    void auditorFromIdToken() {
        OidcUserAuthority authority = authorityWith("realm_access",
                Map.of("roles", List.of("auditor", "offline_access")));

        assertThat(mapper.mapAuthorities(List.of(authority)))
                .extracting(GrantedAuthority::getAuthority)
                .contains("ROLE_AUDITOR", "ROLE_OFFLINE_ACCESS");
    }

    @Test
    @DisplayName("a token without realm_access gives no role")
    void missingClaimNoRoles() {
        assertThat(mapper.mapAuthorities(List.of(authorityWith("email_verified", true))))
                .extracting(GrantedAuthority::getAuthority)
                .noneMatch(name -> name.startsWith("ROLE_"));
    }

    @Test
    @DisplayName("a realm_access that is not a map of lists gives no role")
    void nonListClaimNoRoles() {
        assertThat(mapper.mapAuthorities(List.of(authorityWith("realm_access", "auditor"))))
                .extracting(GrantedAuthority::getAuthority)
                .noneMatch(name -> name.startsWith("ROLE_"));
        assertThat(mapper.mapAuthorities(List.of(authorityWith("realm_access", Map.of("roles", "auditor")))))
                .extracting(GrantedAuthority::getAuthority)
                .noneMatch(name -> name.startsWith("ROLE_"));
    }

    @Test
    @DisplayName("an authority that is not the ID token's keeps as it was; the roles are added, not swapped in")
    void otherAuthoritiesKept() {
        List<GrantedAuthority> mapped = List.copyOf(mapper.mapAuthorities(List.of(
                new SimpleGrantedAuthority("SCOPE_openid"),
                authorityWith("realm_access", Map.of("roles", List.of("auditor"))))));

        assertThat(mapped).extracting(GrantedAuthority::getAuthority).contains("SCOPE_openid", "ROLE_AUDITOR");
    }
}
