package com.elioo.appointment.integration.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.LogLines;
import com.elioo.appointment.integration.TestTraceparents;

import tools.jackson.databind.JsonNode;

/**
 * Tenancy off (P51, Review Focus 4): a token that names a tenant is an ordinary token. The caller
 * has none and no log line carries a {@code tenantId}, so a service without the tenancy layer
 * behaves as it always did whatever its issuer puts in the token. The property is set to
 * {@code false} here because a tenancy render imports the layer's {@code true}; the readiness group is set back to
 * the probes alone, as there is no {@code tenantRegistry} indicator without tenancy. {@code spring.liquibase.contexts}
 * is {@code single} for the same reason: the analytics service kind refuses tenancy off beside its {@code tenancy}
 * changesets (GUIDE §19), and in any other service no changeset has a context, so it changes nothing.
 */
@DisplayName("Caller tenant, tenancy off")
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
    "elioo.tenancy.enabled=false",
    "spring.liquibase.contexts=single",
    "management.endpoint.health.group.readiness.include=readinessState"
})
@Import(WhoAmIRoute.class)
class CallerTenantOffIntegrationTest extends AbstractIntegrationTest {

    @Test
    @DisplayName("the tenant claim is ignored: no tenant on the caller, none on any line")
    void tenantClaimIgnoredWhenTenancyOff(CapturedOutput output) {
        String traceId = TestTraceparents.newTraceId();

        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forTenant("user-a", "alpha", "KIT-A"));
                    headers.set("traceparent", TestTraceparents.header(traceId, true));
                })
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.userId").isEqualTo("user-a")
                .jsonPath("$.tenantId").doesNotExist();

        List<JsonNode> lines = LogLines.withTraceId(output, traceId);
        assertThat(lines).as("request and response lines (an empty list would pass for the wrong reason)")
                .hasSizeGreaterThanOrEqualTo(2);
        assertThat(lines).allSatisfy(line -> assertThat(line.path(MDCKeys.TENANT_ID).isMissingNode())
                .as("tenantId on %s", line.path("message").asString()).isTrue());
    }
}
