package {{root}}.integration.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import {{root}}.core.security.TokenRevocationCheck;
import {{root}}.integration.AbstractIntegrationTest;

import reactor.core.publisher.Mono;

/** strict mode: a verified token is also checked for revocation, in both directions (decided: D4). */
@DisplayName("Security, strict mode")
@Import({WhoAmIRoute.class, StrictModeIntegrationTest.RevokesOneSubject.class})
@TestPropertySource(properties = "elioo.security.mode=strict")
class StrictModeIntegrationTest extends AbstractIntegrationTest {

    @TestConfiguration
    static class RevokesOneSubject {

        @Bean
        TokenRevocationCheck revocationCheck() {
            return jwt -> Mono.just("user-revoked".equals(jwt.getSubject()));
        }
    }

    @Test
    @DisplayName("a revoked token is 401")
    void revokedTokenIs401() {
        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-revoked")))
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("a token that is not revoked passes")
    void liveTokenPasses() {
        webTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a")))
                .exchange()
                .expectStatus().isOk();
    }
}
