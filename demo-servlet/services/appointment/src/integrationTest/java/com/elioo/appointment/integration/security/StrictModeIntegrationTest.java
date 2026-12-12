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
import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.security.TokenRevocationCheck;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.LogLines;
import com.elioo.appointment.integration.TestTraceparents;

import tools.jackson.databind.JsonNode;

/**
 * strict mode: a verified token is also checked for revocation, in both directions (decided: D4). Tenancy on
 * (the tenant claims are read, P51), so a tenant's token and {@code X-Subject-Ref} take part: the check runs
 * after the token's userId and tenantId are on the log lines and before {@code X-Subject-Ref} is read, on both
 * stacks (GUIDE §6).
 */
@DisplayName("Security, strict mode")
@ExtendWith(OutputCaptureExtension.class)
@Import({WhoAmIRoute.class, StrictModeIntegrationTest.RevokesOneSubject.class})
@TestPropertySource(properties = {"elioo.security.mode=strict", "elioo.tenancy.enabled=true"})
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

    @Test
    @DisplayName("a revoked api-client token is 401 AUTH_REQUIRED whatever its other headers: a malformed X-Subject-Ref never makes it 400")
    void revokedTokenIs401WhateverItsHeaders() {
        for (String subjectRef : List.of("bad value", ",", "doc-17")) {
            restTestClient.get().uri(WhoAmIRoute.PATH)
                    .headers(headers -> {
                        headers.setBearerAuth(TestJwts.forApiClient("user-revoked", "alpha", "KIT-A"));
                        headers.set(HeaderNames.SUBJECT_REF, subjectRef);
                    })
                    .exchange()
                    .expectStatus().isUnauthorized()
                    .expectBody()
                    .jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");
        }
    }

    @Test
    @DisplayName("a revoked token's refusal is logged with the token's userId and tenantId")
    void revokedRefusalCarriesUserIdAndTenantId(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forTenant("user-revoked", "alpha", "KIT-A"));
                    headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
                })
                .exchange()
                .expectStatus().isUnauthorized();

        assertCallerOn(linesStartingWith(output, traceId, "Request refused at"), "user-revoked");
    }

    @Test
    @DisplayName("the revocation check failing is logged, and refused, with the token's userId and tenantId")
    void checkDownLinesCarryUserIdAndTenantId(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forTenant("user-check-down", "alpha", "KIT-A"));
                    headers.set(HeaderNames.TRACEPARENT, TestTraceparents.header(traceId, true));
                })
                .exchange()
                .expectStatus().isEqualTo(503);

        assertCallerOn(linesStartingWith(output, traceId, "Token revocation check failed at"), "user-check-down");
        assertCallerOn(linesStartingWith(output, traceId, "Request refused at"), "user-check-down");
    }

    /** The request's JSON log lines whose message starts with the prefix. */
    private static List<JsonNode> linesStartingWith(CapturedOutput output, String traceId, String prefix) {
        return LogLines.withTraceId(output, traceId).stream()
                .filter(line -> line.path("message").asString().startsWith(prefix))
                .toList();
    }

    /** At least one line, and every one carries the caller's userId and the tenant alpha. */
    private static void assertCallerOn(List<JsonNode> lines, String userId) {
        assertThat(lines).as("the lines").isNotEmpty().allSatisfy(line -> {
            assertThat(line.path(MDCKeys.USER_ID).asString()).as("userId on %s", line.path("message").asString()).isEqualTo(userId);
            assertThat(line.path(MDCKeys.TENANT_ID).asString()).as("tenantId on %s", line.path("message").asString()).isEqualTo("alpha");
        });
    }
}
