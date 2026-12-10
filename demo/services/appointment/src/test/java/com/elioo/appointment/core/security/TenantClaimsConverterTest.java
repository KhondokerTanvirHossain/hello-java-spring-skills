package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;

/** The tenant claims of a verified token (P51). */
@DisplayName("TenantClaimsConverter")
class TenantClaimsConverterTest {

    private static Jwt jwt(Object tenant, Object mode) {
        Jwt.Builder builder = Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .subject("user-a")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .claim("roles", List.of("DOCTOR", "NURSE"));
        if (tenant != null) {
            builder.claim(TenantJwtAuthenticationToken.TENANT_CLAIM, tenant);
        }
        if (mode != null) {
            builder.claim(TenantJwtAuthenticationToken.MODE_CLAIM, mode);
        }
        return builder.build();
    }

    private static JwtAuthenticationConverter delegate() {
        JwtAuthenticationConverter delegate = new JwtAuthenticationConverter();
        delegate.setJwtGrantedAuthoritiesConverter(token -> token.<List<String>>getClaim("roles").stream()
                .<GrantedAuthority>map(role -> new SimpleGrantedAuthority("ROLE_" + role))
                .toList());
        return delegate;
    }

    private static TenantClaimsConverter converter() {
        return new TenantClaimsConverter(delegate());
    }

    @Test
    @DisplayName("the tenant and its mode are read from the claims")
    void readsTenantAndMode() {
        AbstractAuthenticationToken authentication = converter().convert(jwt("alpha", "realm"));

        assertThat(authentication).isInstanceOfSatisfying(TenantJwtAuthenticationToken.class, token -> {
            assertThat(token.tenantId()).isEqualTo("alpha");
            assertThat(token.tenantMode()).isEqualTo("realm");
            assertThat(token.getName()).isEqualTo("user-a");
        });
    }

    @Test
    @DisplayName("a claim that is no slug is no tenant, and never an exception")
    void malformedTenantClaimIsNoTenant() {
        for (Object claim : new Object[] {"../x", "Alpha", "a", "", 42, List.of("alpha")}) {
            TenantJwtAuthenticationToken token = (TenantJwtAuthenticationToken) converter().convert(jwt(claim, "realm"));

            assertThat(token.tenantId()).as("tenant claim %s", claim).isNull();
        }
    }

    @Test
    @DisplayName("a token without the claims has no tenant and no mode")
    void noClaimsIsNoTenant() {
        TenantJwtAuthenticationToken token = (TenantJwtAuthenticationToken) converter().convert(jwt(null, null));

        assertThat(token.tenantId()).isNull();
        assertThat(token.tenantMode()).isNull();
    }

    @Test
    @DisplayName("the delegate's authorities, name and token survive")
    void keepsDelegatesAuthorities() {
        Jwt jwt = jwt("alpha", TenantJwtAuthenticationToken.API_CLIENT);
        AbstractAuthenticationToken plain = delegate().convert(jwt);

        AbstractAuthenticationToken authentication = converter().convert(jwt);

        assertThat(authentication.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactlyInAnyOrderElementsOf(plain.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList())
                .contains("ROLE_DOCTOR", "ROLE_NURSE");
        assertThat(authentication.isAuthenticated()).isTrue();
        assertThat(((TenantJwtAuthenticationToken) authentication).getToken()).isSameAs(jwt);
        assertThat(((TenantJwtAuthenticationToken) authentication).tenantMode()).isEqualTo("api-client");
    }

    @Test
    @DisplayName("an authentication that is no JWT token passes through as the delegate made it")
    void otherAuthenticationsPassThrough() {
        AbstractAuthenticationToken other = new AbstractAuthenticationToken(List.of()) {
            @Override
            public Object getCredentials() {
                return "";
            }

            @Override
            public Object getPrincipal() {
                return "p";
            }
        };
        Converter<Jwt, AbstractAuthenticationToken> delegate = token -> other;

        assertThat(new TenantClaimsConverter(delegate).convert(jwt("alpha", "realm"))).isSameAs(other);
    }
}
