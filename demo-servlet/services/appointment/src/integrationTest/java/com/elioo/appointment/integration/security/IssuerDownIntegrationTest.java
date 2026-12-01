package com.elioo.appointment.integration.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import com.elioo.appointment.integration.AbstractIntegrationTest;

/**
 * A developer runs the service without the mock issuer (GUIDE §6): the app still starts and
 * answers health; an API call is 503 DOWNSTREAM_UNAVAILABLE (the issuer is down, not the token
 * wrong), never a 500 and never a 401 that sends a client into a re-login loop.
 */
@DisplayName("Security, issuer unreachable")
@Import(WhoAmIRoute.class)
@TestPropertySource(properties = {
    "elioo.test.real-decoder=true",
    "spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:1/none"
})
class IssuerDownIntegrationTest extends AbstractIntegrationTest {

    @Test
    @DisplayName("health answers while the issuer is down")
    void healthAnswers() {
        restTestClient.get().uri("/actuator/health")
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("an API call is 503 DOWNSTREAM_UNAVAILABLE in the envelope, not 500, while the issuer is down")
    void apiCallIsRefused() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("DOWNSTREAM_UNAVAILABLE");
    }
}
