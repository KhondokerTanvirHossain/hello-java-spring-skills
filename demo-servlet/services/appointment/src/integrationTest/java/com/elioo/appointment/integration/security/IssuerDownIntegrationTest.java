package com.elioo.appointment.integration.security;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import com.elioo.appointment.integration.AbstractIntegrationTest;

/**
 * A developer runs the service without the mock issuer (GUIDE §6): the app still starts and
 * answers health; an API call is 503 DOWNSTREAM_UNAVAILABLE (the issuer is down, not the token
 * wrong), never a 500 and never a 401 that sends a client into a re-login loop. The issuer is a loopback port held for
 * the class and never listening (GUIDE §11): down, and never another process's.
 */
@DisplayName("Security, issuer unreachable")
@Import(WhoAmIRoute.class)
@TestPropertySource(properties = "elioo.test.real-decoder=true")
class IssuerDownIntegrationTest extends AbstractIntegrationTest {

    /** The issuer's port: bound on the loopback address, never listening, held until the class is done. */
    private static final Socket ISSUER = heldPort();

    private static Socket heldPort() {
        Socket held = new Socket();
        try {
            held.bind(new InetSocketAddress("127.0.0.1", 0));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return held;
    }

    @DynamicPropertySource
    static void downIssuer(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri",
                () -> "http://127.0.0.1:" + ISSUER.getLocalPort() + "/none");
    }

    @AfterAll
    static void releaseIssuerPort() throws IOException {
        ISSUER.close();
    }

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
