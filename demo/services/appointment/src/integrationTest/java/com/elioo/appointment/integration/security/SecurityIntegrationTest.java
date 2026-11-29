package com.elioo.appointment.integration.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

import com.elioo.appointment.integration.AbstractIntegrationTest;

/**
 * The default mode, standard (GUIDE §6, decided: D4): every API call carries a verified JWT;
 * health needs none. Failures answer 401 in the envelope.
 */
@DisplayName("Security, standard mode")
@Import(WhoAmIRoute.class)
class SecurityIntegrationTest extends AbstractIntegrationTest {

    @Test
    @DisplayName("no token is 401 AUTH_REQUIRED in the envelope")
    void noTokenIs401() {
        webTestClient.get().uri(WhoAmIRoute.PATH)
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");
    }

    @Test
    @DisplayName("an expired token is 401")
    void expiredTokenIs401() {
        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.expired("user-a")))
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("a token signed by another key is 401")
    void otherKeyIs401() {
        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.signedByOtherKey("user-a")))
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("a forged identity header without a token is still 401")
    void identityHeaderAloneIs401() {
        webTestClient.get().uri(WhoAmIRoute.PATH)
                .header("x-identity", "user-a")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("a valid token reaches the endpoint as its subject, with its roles")
    void validTokenReachesTheEndpoint() {
        webTestClient.get().uri(WhoAmIRoute.DOCTOR_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-B")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.userId").isEqualTo("user-a")
                .jsonPath("$.roles[0]").isEqualTo("KIT-B");
    }

    @Test
    @DisplayName("health needs no token")
    void healthNeedsNoToken() {
        webTestClient.get().uri("/actuator/health")
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("a signed token without a subject is 401, not 500")
    void tokenWithoutSubjectIs401() {
        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.withoutSubject()))
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");
    }

    @Test
    @DisplayName("a token for one role on another role's route is 403 AUTH_FORBIDDEN in the envelope (accepted: P20)")
    void anotherRolesRouteIs403() {
        webTestClient.get().uri(WhoAmIRoute.DOCTOR_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");
    }

    @Test
    @DisplayName("a token with no role is 403 on a role route")
    void noRoleIs403() {
        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a")))
                .exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("a path whose role segment is no configured role is 403, even with a valid token (deny by default)")
    void unknownRoleSegmentIs403() {
        webTestClient.get().uri("/api/v1/test/nurse/whoami")
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A", "KIT-B")))
                .exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("a public route needs no token")
    void publicRouteNeedsNoToken() {
        webTestClient.get().uri(WhoAmIRoute.PUBLIC_PATH)
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class).isEqualTo("pong");
    }
}
