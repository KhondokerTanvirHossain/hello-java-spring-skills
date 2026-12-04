package com.elioo.appointment.integration.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.security.TokenRevocationCheck;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.LogLines;
import com.elioo.appointment.integration.TestTraceparents;

import tools.jackson.databind.JsonNode;

/** strict mode: a verified token is also checked for revocation, in both directions (decided: D4). */
@DisplayName("Security, strict mode")
@ExtendWith(OutputCaptureExtension.class)
@Import({WhoAmIRoute.class, StrictModeIntegrationTest.RevokesOneSubject.class})
@TestPropertySource(properties = "elioo.security.mode=strict")
class StrictModeIntegrationTest extends AbstractIntegrationTest {

    @TestConfiguration
    static class RevokesOneSubject {

        @Bean
        TokenRevocationCheck revocationCheck() {
            return jwt -> {
                if ("user-check-down".equals(jwt.getSubject())) {
                    throw new IllegalStateException("revocation store unreachable");
                }
                return "user-revoked".equals(jwt.getSubject());
            };
        }
    }

    @Test
    @DisplayName("a revoked token is 401")
    void revokedTokenIs401() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-revoked", "KIT-A")))
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("a token that is not revoked passes")
    void liveTokenPasses() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("the revocation check failing is 503 in the envelope, and the request's query never reaches a log")
    void revocationCheckDownIs503(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        restTestClient.get().uri(WhoAmIRoute.PATH + "?mobile=01788888888")
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.token("user-check-down", "KIT-A"));
                    headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
                })
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("DOWNSTREAM_UNAVAILABLE");

        List<String> lines = LogLines.json(output).stream().map(JsonNode::toString).toList();
        assertThat(lines).as("log lines of this request").anyMatch(line -> line.contains(traceId));
        assertThat(lines).noneMatch(line -> line.contains("01788888888"));
    }
}
