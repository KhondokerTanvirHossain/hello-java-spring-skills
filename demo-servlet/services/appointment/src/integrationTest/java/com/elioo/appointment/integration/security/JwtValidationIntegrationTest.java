package com.elioo.appointment.integration.security;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

/**
 * The production decoder, Boot's own, against an issuer's key set served by WireMock (GUIDE §6,
 * decided: D4): signature, issuer and audience are checked by the code that runs in production,
 * not by the test decoder the other integration tests use.
 */
@DisplayName("JWT validation with Boot's decoder")
@Import(WhoAmIRoute.class)
class JwtValidationIntegrationTest extends AbstractIntegrationTest {

    static final WireMockServer ISSUER =
            new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());

    static {
        ISSUER.start();
        ISSUER.stubFor(get(urlEqualTo("/jwks")).willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withBody(TestJwts.jwkSet())));
    }

    @DynamicPropertySource
    static void realDecoder(DynamicPropertyRegistry registry) {
        registry.add("elioo.test.real-decoder", () -> "true");
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> ISSUER.baseUrl() + "/jwks");
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> TestJwts.ISSUER);
    }

    @Test
    @DisplayName("a token from the issuer, for this service, passes")
    void validTokenPasses() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("a token the same issuer minted for another service is 401")
    void otherAudienceIs401() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.forAudience("user-a", "another-service")))
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("a token from another issuer, signed with a key we trust, is 401")
    void otherIssuerIs401() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.fromIssuer("user-a", "http://elsewhere")))
                .exchange()
                .expectStatus().isUnauthorized();
    }
}
