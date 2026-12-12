package com.elioo.tenants.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import com.elioo.tenants.config.TokenValidators;
import com.elioo.tenants.support.DownPort;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/**
 * A real {@code Authorization: Bearer} header through the real chain: the decoder is a Nimbus decoder on a local key with
 * the production validators (issuer and audience), so the authorities come from the chain's own converter and a token of
 * another audience is refused. Nothing here is posted to {@code jwt()}, which would bypass the converter.
 */
@Import(BearerTokenIntegrationTest.LocalKeyDecoder.class)
@DisplayName("API bearer tokens through the real chain")
class BearerTokenIntegrationTest extends ApiTestBase {

    private static final String ISSUER = DownPort.url() + "/realms/platform";
    private static final KeyPair KEYS = newKeys();

    private static KeyPair newKeys() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class LocalKeyDecoder {

        @Bean
        @Primary
        JwtDecoder localKeyDecoder(@Value("${REGISTRY_JWT_ISSUER_URI}") String issuer,
                @Value("${REGISTRY_JWT_AUDIENCE}") String audience) {
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey((RSAPublicKey) KEYS.getPublic()).build();
            decoder.setJwtValidator(TokenValidators.of(issuer, audience));
            return decoder;
        }
    }

    private static String bearer(String audience, String... roles) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(ISSUER).subject("sub-alice")
                .claim("preferred_username", "alice").audience(audience == null ? List.of() : List.of(audience))
                .claim("realm_access", Map.of("roles", List.of(roles)))
                .issueTime(Date.from(Instant.now())).expirationTime(Date.from(Instant.now().plusSeconds(600))).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
        jwt.sign(new RSASSASigner((RSAPrivateKey) KEYS.getPrivate()));
        return "Bearer " + jwt.serialize();
    }

    @Test
    @DisplayName("a token of the right audience with the platform-admin role is 200: the chain's converter reads the roles")
    void rightAudienceAndRoleIs200() throws Exception {
        mvc.perform(get("/api/tenants").header("Authorization", bearer("tenant-registry", "platform-admin")))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("a token without the role is 403")
    void withoutTheRoleIs403() throws Exception {
        mvc.perform(get("/api/tenants").header("Authorization", bearer("tenant-registry", "auditor")))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("AUTH_FORBIDDEN"));
    }

    @Test
    @DisplayName("a token of another audience is 401, whatever its role")
    void wrongAudienceIs401() throws Exception {
        mvc.perform(get("/api/tenants").header("Authorization", bearer("some-other-service", "platform-admin")))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
    }

    @Test
    @DisplayName("a token with no audience is 401")
    void noAudienceIs401() throws Exception {
        mvc.perform(get("/api/tenants").header("Authorization", bearer(null, "platform-admin")))
                .andExpect(status().isUnauthorized());
    }
}
