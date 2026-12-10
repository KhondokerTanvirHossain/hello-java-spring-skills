package com.elioo.gateway.integration.tenant;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.github.tomakehurst.wiremock.verification.LoggedRequest;

/** A caller never names its tenant (T section 5.9): every header that tries is removed, and the token decides. */
@ExtendWith(OutputCaptureExtension.class)
class CallerTenantHeaderIntegrationTest extends AbstractTenancyIntegrationTest {

    private static final String PATIENT = "/api/v2/appointment/patient/me";
    private static final String ACME = """
            {"id":"acme","name":"Acme","modes":["realm"],"identity":{"realm":"t-acme"},
             "hosts":["acme.it.example"],"status":"active","plan":"standard","limits":{"requestsPerSecond":50},
             "updatedAt":"2026-12-08T10:00:00Z"}""";
    private static final String BETA = """
            {"id":"beta","name":"Beta","modes":["realm"],"identity":{"realm":"t-beta"},
             "hosts":["beta.it.example"],"status":"active","plan":"standard","limits":{"requestsPerSecond":50},
             "updatedAt":"2026-12-08T10:00:00Z"}""";

    @BeforeEach
    void reset() {
        resetServers();
        tenant(ACME);
        tenant(BETA);
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    private static String acmeToken() {
        return realmToken("t-acme", "u1", Map.of("client_id", "web", "tenant_id", "acme", "tenant_mode", "realm"));
    }

    @Test
    void callerTenantHeaderIsIgnored(CapturedOutput output) {
        String traceId = client.get().uri(PATIENT).header("Host", "acme.it.example")
                .header("Authorization", "Bearer " + acmeToken())
                .header("X-Tenant", "beta").header("X-Tenant-Id", "beta").header("tenantId", "beta")
                .header("baggage", "tenantId=beta").header("X-Subject-Ref", "dr-9")
                .exchange().expectStatus().isOk().returnResult(String.class).getResponseHeaders().getFirst("Trace-Id");

        List<LoggedRequest> seen = appointment.findAll(anyRequestedFor(anyUrl()));
        assertThat(seen).hasSize(1);
        LoggedRequest request = seen.get(0);
        for (String name : List.of("X-Tenant", "X-Tenant-Id", "tenantId", "X-Subject-Ref")) {
            assertThat(request.containsHeader(name)).as(name).isFalse();
        }
        assertThat(request.getHeader("baggage")).isEqualTo("userId=u1").doesNotContain("tenantId");

        await().atMost(Duration.ofSeconds(5)).untilAsserted(
                () -> assertThat(TenantGateIntegrationTest.accessLines(output, traceId)).hasSize(1));
        assertThat(TenantGateIntegrationTest.accessLines(output, traceId).get(0)).contains("\"tenantId\":\"acme\"");
    }

    @Test
    void subjectRefLowercaseNameIsStillStripped() {
        client.get().uri(PATIENT).header("Host", "acme.it.example").header("Authorization", "Bearer " + acmeToken())
                .header("x-subject-ref", "dr-9").exchange().expectStatus().isOk();

        List<LoggedRequest> seen = appointment.findAll(anyRequestedFor(anyUrl()));
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).containsHeader("X-Subject-Ref")).isFalse();
    }
}
