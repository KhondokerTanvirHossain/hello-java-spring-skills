package com.elioo.tenants.console;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

@DisplayName("RealmRolesMapper")
class RealmRolesMapperTest {

    private final RealmRolesMapper mapper = new RealmRolesMapper();

    private static Jwt jwt(Object realmAccess) {
        Jwt.Builder builder = Jwt.withTokenValue("t").header("alg", "none").subject("s")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60));
        if (realmAccess != null) {
            builder.claim("realm_access", realmAccess);
        }
        return builder.build();
    }

    @Test
    @DisplayName("each realm role becomes ROLE_<UPPER>")
    void rolesBecomeAuthorities() {
        assertThat(mapper.convert(jwt(Map.of("roles", List.of("platform-admin", "auditor")))))
                .extracting(Object::toString).containsExactlyInAnyOrder("ROLE_PLATFORM-ADMIN", "ROLE_AUDITOR");
    }

    @Test
    @DisplayName("a claim of any other shape, a blank role or a non-text role adds nothing")
    void otherShapesAddNothing() {
        assertThat(mapper.convert(jwt(null))).isEmpty();
        assertThat(mapper.convert(jwt("platform-admin"))).isEmpty();
        assertThat(mapper.convert(jwt(Map.of("roles", "platform-admin")))).isEmpty();
        assertThat(mapper.convert(jwt(Map.of("roles", List.of(" ", 7))))).isEmpty();
    }
}
